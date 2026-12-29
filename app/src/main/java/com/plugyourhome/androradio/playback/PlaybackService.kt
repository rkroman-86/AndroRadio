package com.plugyourhome.androradio.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.cast.CastPlayer
import com.google.android.gms.cast.framework.CastContext
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import android.os.Bundle
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.plugyourhome.androradio.dlna.DlnaCommands
import com.plugyourhome.androradio.dlna.DlnaDevice
import com.plugyourhome.androradio.dlna.DlnaPlayer
import com.plugyourhome.androradio.dlna.RemoteOutput
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import com.google.common.collect.ImmutableList
import com.plugyourhome.androradio.R
import java.util.Locale
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.plugyourhome.androradio.AndroRadioApp
import com.plugyourhome.androradio.MainActivity
import com.plugyourhome.androradio.data.RadioBrowserApi
import com.plugyourhome.androradio.data.Station
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Service de lecture : ExoPlayer + MediaSession.
 * Il fournit gratuitement la notification, l'écran verrouillé, les boutons Bluetooth,
 * la gestion du focus audio et la reprise de la dernière station.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {

    private var mediaSession: MediaLibrarySession? = null

    /** Stations déjà présentées à Android Auto (stations locales, recherche) : retrouvées par leur identifiant. */
    private val knownStations = HashMap<String, Station>()
    private var localStations: List<Station>? = null
    private val searchResults = HashMap<String, List<Station>>()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private var retryCount = 0
    private var localPlayer: ExoPlayer? = null

    /** Lecteur normal de la session : téléphone ou Google Cast (CastPlayer). */
    private var mainPlayer: Player? = null

    /** Diffusion DLNA en cours (null sinon) : son lecteur remplace mainPlayer dans la session. */
    private var dlna: DlnaPlayer? = null
    private var dlnaOutput: RemoteOutput? = null
    private var dlnaVolumeJob: kotlinx.coroutines.Job? = null

    private val app get() = application as AndroRadioApp
    private val store get() = app.store

    override fun onCreate() {
        super.onCreate()

        val httpFactory = OkHttpDataSource.Factory(RadioBrowserApi.defaultClient())
            .setUserAgent(RadioBrowserApi.USER_AGENT)
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true) // pause si le casque est débranché
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        player.addListener(RetryListener(player))
        localPlayer = player

        // Google Cast : CastPlayer bascule tout seul entre ce lecteur local et un appareil Cast
        // (choisi dans l'appli ou dans le panneau de sortie d'Android). Sans services Google, lecture locale seule.
        val sessionPlayer: Player = runCatching { CastPlayer.Builder(this).setLocalPlayer(player).build() }
            .getOrElse { player }
        sessionPlayer.repeatMode = Player.REPEAT_MODE_ALL // ⏭ après la dernière favorite revient à la première
        mainPlayer = sessionPlayer

        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        mediaSession = MediaLibrarySession.Builder(this, NowPlayingPlayer(sessionPlayer), SessionCallback())
            .setSessionActivity(openApp)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaSession

    /**
     * Appli fermée depuis les applis récentes : on arrête tout (téléphone, Cast et DLNA)
     * et le service s'arrête, comme demandé.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // Arrête l'appareil DLNA et remet le lecteur normal dans la session
        // (avant, on vidait la liste du lecteur DLNA, ce qui plantait l'appli)
        runCatching { disconnectDlna(resume = false) }
        mediaSession?.player?.let { player ->
            player.stop()
            if (player.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS)) {
                runCatching { player.clearMediaItems() }
            }
        }
        runCatching { CastContext.getSharedInstance(this).sessionManager.endCurrentSession(true) }
        pauseAllPlayersAndStopSelf()
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        dlna?.release()
        dlna = null
        serviceScope.cancel()
        mediaSession?.release()
        mainPlayer?.release() // CastPlayer (ou lecteur local) : libéré une seule fois ici
        localPlayer?.release() // au cas où CastPlayer ne libère pas le lecteur local
        localPlayer = null
        mediaSession = null
        super.onDestroy()
    }

    /**
     * Métadonnées présentées à la notification et à l'appli : le morceau en cours en titre,
     * le nom de la station en artiste. Sans morceau connu, le nom de la station en titre.
     */
    private class NowPlayingPlayer(val inner: Player) : ForwardingPlayer(inner) {

        // Radio en direct : ⏮ ⏭ changent toujours de station (jamais « retour au début »).
        override fun seekToNext() = seekToNextMediaItem()
        override fun seekToPrevious() = seekToPreviousMediaItem()

        // Pas de durée ni de position exploitable : pas de barre 00:00.
        override fun isCurrentMediaItemSeekable() = false
        override fun getDuration() = C.TIME_UNSET
        override fun getContentDuration() = C.TIME_UNSET

        override fun getMediaMetadata(): MediaMetadata {
            val metadata = super.getMediaMetadata()
            val station = currentMediaItem?.mediaMetadata?.station ?: metadata.station ?: return metadata
            val builder = metadata.buildUpon()
            if (metadata.title.isNullOrBlank()) builder.setTitle(station)
            if (metadata.artist.isNullOrBlank()) builder.setArtist(station)
            if (metadata.artworkUri == null) {
                currentMediaItem?.mediaMetadata?.artworkUri?.let(builder::setArtworkUri)
            }
            return builder.build()
        }
    }

    /** Reconnexion automatique (3 essais) quand un flux décroche. */
    private inner class RetryListener(private val player: Player) : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) retryCount = 0
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            retryCount = 0
            handler.removeCallbacksAndMessages(null)
            // Changement par ⏮ ⏭ (notification, casque, voiture) : la station rejoint l'historique.
            // Radio Browser demande de signaler chaque écoute lancée (compteur de clics).
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) {
                Station.fromMetadata(mediaItem?.mediaMetadata)?.let { station ->
                    store.addRecent(station)
                    serviceScope.launch { app.api.registerClick(station.uuid) }
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                player.seekToDefaultPosition()
                player.prepare()
                return
            }
            if (retryCount >= MAX_RETRIES || player.mediaItemCount == 0) return
            retryCount++
            handler.postDelayed({
                if (player.playerError != null) {
                    player.prepare()
                    player.play()
                }
            }, RETRY_DELAY_MS * retryCount)
        }
    }

    private inner class SessionCallback : MediaLibrarySession.Callback {

        /** Retire les commandes de déplacement dans le flux : la barre de progression disparaît. */
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult =
            MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .apply {
                    // Seule notre appli peut basculer la lecture vers un appareil DLNA.
                    if (controller.packageName == packageName) {
                        setAvailableSessionCommands(
                            MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                                .add(SessionCommand(DlnaCommands.CONNECT, Bundle.EMPTY))
                                .add(SessionCommand(DlnaCommands.DISCONNECT, Bundle.EMPTY))
                                .add(SessionCommand(DlnaCommands.SET_VOLUME, Bundle.EMPTY))
                                .add(SessionCommand(DlnaCommands.PLAY_STATION, Bundle.EMPTY))
                                .build()
                        )
                    }
                }
                .setAvailablePlayerCommands(
                    MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                        .removeAll(
                            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                            Player.COMMAND_SEEK_BACK,
                            Player.COMMAND_SEEK_FORWARD,
                        )
                        .build()
                )
                .build()

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                DlnaCommands.CONNECT -> {
                    val device = DlnaCommands.deviceFrom(args)
                        ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                    connectDlna(device, DlnaCommands.stationFrom(args))
                }
                DlnaCommands.PLAY_STATION -> {
                    val station = DlnaCommands.stationFrom(args)
                        ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                    playStation(station)
                }
                DlnaCommands.DISCONNECT -> disconnectDlna(args.getBoolean(DlnaCommands.KEY_RESUME, false))
                // Volume réglé depuis l'appli (curseur, touches) : même chemin que l'écran verrouillé
                DlnaCommands.SET_VOLUME -> dlnaOutput?.setVolume(args.getFloat(DlnaCommands.KEY_VOLUME, 0.5f))
                else -> return super.onCustomCommand(session, controller, customCommand, args)
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /**
         * Lancer une station charge en fait la liste des favoris autour d'elle,
         * pour que ⏮ ⏭ passent à la favorite précédente / suivante.
         * Android Auto n'envoie que l'identifiant de la station (ou une recherche vocale) :
         * on retrouve la station à partir de ce qu'on lui a présenté.
         */
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val item = mediaItems.singleOrNull()
            val query = item?.requestMetadata?.searchQuery
            if (query != null) {
                // « Ok Google, mets <station> sur AndroRadio »
                return serviceScope.future {
                    store.awaitLoaded()
                    val found: Station? = if (query.isBlank()) {
                        store.recent.value.firstOrNull() ?: store.favorites.value.firstOrNull { it != null }
                    } else {
                        app.api.searchEverywhere(query, VOICE_SEARCH_LIMIT).firstOrNull()
                    }
                    val station = found ?: throw UnsupportedOperationException("No station for \"$query\"")
                    startedFromCar(station)
                    playlistAround(station)
                }
            }
            val station = item?.let { Station.fromMetadata(it.mediaMetadata) ?: stationFor(it.mediaId) }
                ?: return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            if (controller.packageName != packageName) startedFromCar(station)
            return Futures.immediateFuture(playlistAround(station))
        }

        /** Les URI ne traversent pas le contrôleur : on reconstruit l'élément depuis la station. */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            val resolved = mediaItems.map { item ->
                (Station.fromMetadata(item.mediaMetadata) ?: stationFor(item.mediaId))?.toMediaItem()
                    ?: item.requestMetadata.mediaUri?.let { item.buildUpon().setUri(it).build() }
                    ?: item
            }.toMutableList()
            return Futures.immediateFuture(resolved)
        }

        // --- Android Auto : dossiers Favoris, Derniers écoutés, Stations locales + recherche ---

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(folder(ROOT_ID, getString(R.string.app_name)), params))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = serviceScope.future {
            store.awaitLoaded()
            val items = when (parentId) {
                ROOT_ID -> listOf(
                    folder(FAVORITES_ID, getString(R.string.band_favorites)),
                    folder(RECENT_ID, getString(R.string.band_recent)),
                    folder(LOCAL_ID, localFolderTitle()),
                )
                FAVORITES_ID -> store.favorites.value.filterNotNull().map { it.toMediaItem() }
                RECENT_ID -> store.recent.value.map { it.toMediaItem() }
                LOCAL_ID -> loadLocalStations().map { it.toMediaItem() }
                else -> emptyList()
            }
            LibraryResult.ofItemList(items.paged(page, pageSize), params)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val item = stationFor(mediaId)?.toMediaItem()
            return Futures.immediateFuture(
                item?.let { LibraryResult.ofItem(it, null) } ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE),
            )
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = serviceScope.future {
            val results = runCatching { app.api.searchEverywhere(query, CAR_SEARCH_LIMIT) }.getOrDefault(emptyList())
            results.forEach { knownStations[it.uuid] = it }
            searchResults[query] = results
            session.notifySearchResultChanged(browser, query, results.size, params)
            LibraryResult.ofVoid()
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val items = searchResults[query].orEmpty().map { it.toMediaItem() }
            return Futures.immediateFuture(LibraryResult.ofItemList(items.paged(page, pageSize), params))
        }

        /** « Lecture » depuis un casque Bluetooth ou les commandes système après redémarrage. */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = serviceScope.future {
            store.awaitLoaded()
            val last = store.recent.value.firstOrNull()
                ?: throw UnsupportedOperationException("No station played yet")
            serviceScope.launch { app.api.registerClick(last.uuid) }
            playlistAround(last)
        }
    }

    /**
     * Bascule la session vers un appareil DLNA : le lecteur du téléphone s'arrête et un DlnaPlayer
     * prend sa place, pour que notification, widget, ⏮ ⏭ et volume pilotent l'appareil.
     */
    private fun connectDlna(device: DlnaDevice, station: Station?) {
        val session = mediaSession ?: return
        val main = mainPlayer ?: return
        val last = station ?: Station.fromMetadata(main.currentMediaItem?.mediaMetadata) ?: store.recent.value.firstOrNull()

        dlna?.release()
        dlnaOutput?.disconnect()
        main.stop()

        val output = RemoteOutput(this, serviceScope)
        val player = DlnaPlayer(output, serviceScope) { started ->
            store.addRecent(started)
            serviceScope.launch { app.api.registerClick(started.uuid) }
        }
        dlnaOutput = output
        dlna = player
        output.connect(device, last)
        if (last != null) {
            val playlist = playlistAround(last)
            player.start(
                playlist.mediaItems.mapNotNull { Station.fromMetadata(it.mediaMetadata) },
                playlist.startIndex,
            )
        }
        session.player = NowPlayingPlayer(player)
        session.setSessionExtras(DlnaCommands.extrasFor(device, null))
        // L'appli suit le volume réel de l'appareil via les extras de session
        dlnaVolumeJob?.cancel()
        dlnaVolumeJob = serviceScope.launch {
            output.state.map { it.volume }.distinctUntilChanged().collect { v ->
                if (dlnaOutput === output) session.setSessionExtras(DlnaCommands.extrasFor(device, v))
            }
        }
    }

    /** Revient au lecteur normal ; la station reprend sur le téléphone si demandé. */
    private fun disconnectDlna(resume: Boolean) {
        val session = mediaSession ?: return
        val main = mainPlayer ?: return
        val station = dlnaOutput?.disconnect()
        dlna?.release()
        dlna = null
        dlnaOutput = null
        session.player = NowPlayingPlayer(main)
        dlnaVolumeJob?.cancel()
        dlnaVolumeJob = null
        session.setSessionExtras(Bundle.EMPTY)
        if (resume && station != null) {
            val playlist = playlistAround(station)
            main.setMediaItems(playlist.mediaItems, playlist.startIndex, C.TIME_UNSET)
            main.prepare()
            main.play()
        }
    }

    /**
     * Change de station sur le lecteur actif de la session. Sur le téléphone ou Cast,
     * le flux en cours est d'abord arrêté, puis la nouvelle liste est chargée et lancée.
     */
    private fun playStation(station: Station) {
        val player = mediaSession?.player ?: return
        val playlist = playlistAround(station)
        if (dlna == null) player.stop()
        player.setMediaItems(playlist.mediaItems, playlist.startIndex, C.TIME_UNSET)
        player.prepare()
        player.play()
    }

    /** Favorites dans leur ordre ; une station hors favoris est placée en tête. */
    private fun playlistAround(station: Station): MediaSession.MediaItemsWithStartPosition {
        val favorites = store.favorites.value.filterNotNull()
        val index = favorites.indexOfFirst { it.uuid == station.uuid }
        val list = if (index >= 0) favorites else listOf(station) + favorites
        return MediaSession.MediaItemsWithStartPosition(
            list.map { it.toMediaItem() },
            if (index >= 0) index else 0,
            C.TIME_UNSET,
        )
    }

    /** Station connue du service : favoris, historique, puis ce qui a été montré à Android Auto. */
    private fun stationFor(id: String): Station? {
        if (id.isBlank()) return null
        return store.favorites.value.firstOrNull { it?.uuid == id }
            ?: store.recent.value.firstOrNull { it.uuid == id }
            ?: knownStations[id]
    }

    /** Écoute lancée depuis la voiture (ou la voix) : elle rejoint l'historique, comme dans l'appli. */
    private fun startedFromCar(station: Station) {
        store.addRecent(station)
        serviceScope.launch { runCatching { app.api.registerClick(station.uuid) } }
    }

    private val countryCode: String
        get() = android.content.res.Resources.getSystem().configuration.locales[0].country.orEmpty()

    private fun localFolderTitle(): String {
        val code = countryCode
        return if (code.isEmpty()) getString(R.string.band_popular)
        else getString(R.string.band_local, Locale("", code).displayCountry)
    }

    /** Stations populaires du pays du téléphone, chargées une fois par session de service. */
    private suspend fun loadLocalStations(): List<Station> {
        localStations?.let { return it }
        val list = runCatching { app.api.popular(countryCode.ifEmpty { null }, CAR_LOCAL_LIMIT) }.getOrDefault(emptyList())
        list.forEach { knownStations[it.uuid] = it }
        if (list.isNotEmpty()) localStations = list
        return list
    }

    private fun folder(id: String, title: String): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
                .build(),
        )
        .build()

    private fun <T> List<T>.paged(page: Int, pageSize: Int): ImmutableList<T> {
        if (pageSize <= 0 || pageSize == Int.MAX_VALUE) return ImmutableList.copyOf(this)
        val from = (page.toLong() * pageSize).coerceAtMost(size.toLong()).toInt()
        return ImmutableList.copyOf(subList(from, (from + pageSize).coerceAtMost(size)))
    }

    companion object {
        private const val MAX_RETRIES = 3
        private const val ROOT_ID = "root"
        private const val FAVORITES_ID = "favorites"
        private const val RECENT_ID = "recent"
        private const val LOCAL_ID = "local"
        private const val CAR_LOCAL_LIMIT = 50
        private const val CAR_SEARCH_LIMIT = 30
        private const val VOICE_SEARCH_LIMIT = 10
        private const val RETRY_DELAY_MS = 2_000L
    }
}
