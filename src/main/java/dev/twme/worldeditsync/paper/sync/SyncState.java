package dev.twme.worldeditsync.paper.sync;

/** What is currently happening to a player's clipboard on this server. */
enum SyncState {

    /** Proxy mode only: the proxy has not told us yet whether it holds a clipboard. */
    PENDING_SYNC,

    /** Ready to detect changes. */
    IDLE,

    /** Finding out whether anything has to be transferred. */
    CHECKING,

    UPLOADING,

    DOWNLOADING
}
