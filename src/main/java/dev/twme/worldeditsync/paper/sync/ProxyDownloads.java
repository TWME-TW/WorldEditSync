package dev.twme.worldeditsync.paper.sync;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.UUID;

import dev.twme.worldeditsync.common.crypto.MessageCipher;
import dev.twme.worldeditsync.common.protocol.ProtocolCodec;
import dev.twme.worldeditsync.common.protocol.ProtocolValidation;
import dev.twme.worldeditsync.common.protocol.TransferMemoryBudget;
import dev.twme.worldeditsync.common.protocol.TransferSession;
import dev.twme.worldeditsync.paper.clipboard.ClipboardSerializer.DecodedClipboard;
import dev.twme.worldeditsync.paper.clipboard.UnreadableClipboardException;
import dev.twme.worldeditsync.paper.sync.PlayerSync.Transfer;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress.Operation;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress.ProgressHandle;
import dev.twme.worldeditsync.paper.util.SchedulerUtil;

/** Receives clipboards from the proxy: request, begin, chunks, acknowledgement. */
final class ProxyDownloads {

    private final ProxySyncEngine engine;
    private final MessageCipher cipher;
    private final TransferMemoryBudget memory;

    ProxyDownloads(ProxySyncEngine engine, MessageCipher cipher, TransferMemoryBudget memory) {
        this.engine = engine;
        this.cipher = cipher;
        this.memory = memory;
    }

    private record Request(String id) implements Transfer {
    }

    /** Continues a handshake after the proxy has announced a clipboard. */
    void request(PlayerSync sync, Transfer handshake) {
        Request request = new Request(UUID.randomUUID().toString());
        if (!sync.replaceTransfer(handshake, request, SyncState.DOWNLOADING)) {
            return;
        }
        engine.sendNow(sync, ProtocolCodec.encodeDownloadRequest(request.id));
        SchedulerUtil.runDelayedAsync(engine.plugin,
                () -> engine.retryDownload(sync, request, "the proxy did not answer"),
                engine.config.getSessionTimeoutMs());
    }

    /** @return false if the message is malformed */
    boolean onBegin(PlayerSync sync, String requestId, DataInputStream in) throws IOException {
        String id = in.readUTF();
        int totalBytes = in.readInt();
        int totalChunks = in.readInt();
        String hash = in.readUTF();
        if (!ProtocolValidation.isSessionId(id) || !ProtocolValidation.isSha256(hash)
                || !ProtocolValidation.exhausted(in)) {
            return false;
        }

        Request request = sync.transfer(Request.class, requestId);
        if (request == null) {
            engine.sendNow(sync, ProtocolCodec.encodeCancel(id, "unexpected_download"));
            return true;
        }
        int chunkSize = engine.config.getChunkSize();
        long maxBytes = (long) engine.config.getMaxClipboardSize() + MessageCipher.ENCRYPTION_OVERHEAD_BYTES;
        if (totalBytes > maxBytes || !TransferSession.isValidLayout(totalBytes, totalChunks, chunkSize)) {
            engine.sendNow(sync, ProtocolCodec.encodeCancel(id, "invalid_download"));
            engine.retryDownload(sync, request, "rejected " + totalBytes + " bytes in " + totalChunks
                    + " chunks; the transfer settings must match the proxy");
            return true;
        }
        if (!memory.tryReserve(totalBytes)) {
            engine.sendNow(sync, ProtocolCodec.encodeCancel(id, "server_busy"));
            engine.retryDownload(sync, request, "the transfer memory limit was reached");
            return true;
        }

        Download download = new Download(
                new TransferSession(id, totalChunks, totalBytes, chunkSize, hash),
                engine.actionBar.begin(sync.player(), Operation.DOWNLOAD));
        if (!sync.replaceTransfer(request, download, SyncState.DOWNLOADING)) {
            download.cancel();
            return true;
        }
        scheduleTimeout(sync, download);
        return true;
    }

    /** @return false if the message is malformed */
    boolean onChunk(PlayerSync sync, String id, DataInputStream in) throws IOException {
        int index = in.readInt();
        int length = in.readInt();
        if (length <= 0 || length > engine.config.getChunkSize()) {
            return false;
        }
        byte[] chunk = in.readNBytes(length);
        Download download = sync.transfer(Download.class, id);
        if (download == null) {
            return true; // Chunks that were in flight when the download ended.
        }
        TransferSession session = download.session;
        try {
            session.addChunk(index, chunk);
        } catch (IllegalArgumentException | IllegalStateException e) {
            fail(sync, download, "invalid_chunk");
            return true;
        }
        if (session.tryClaimCompletion()) {
            if (!engine.workers.submitFirst(() -> decode(sync, download))) {
                fail(sync, download, "scheduler_unavailable");
            }
        } else {
            download.progress.update((double) session.getReceivedBytes() / session.getTotalBytes());
        }
        return true;
    }

    private void decode(PlayerSync sync, Download download) {
        try {
            DecodedClipboard decoded = engine.serializer.decode(
                    cipher.decrypt(download.session.assemble()), download.session.getExpectedHash(),
                    engine.config.getMaxClipboardSize(), engine.config.getMaxClipboardBlocks());
            engine.runOnPlayerThread(sync, () -> apply(sync, download, decoded));
        } catch (UnreadableClipboardException | SecurityException e) {
            engine.runOnPlayerThread(sync, () -> abandon(sync, download, e));
        } catch (RuntimeException | OutOfMemoryError e) {
            // Does nothing if the player left, which releases the session while it is being read.
            fail(sync, download, "download_failed", e);
        }
    }

    private void apply(PlayerSync sync, Download download, DecodedClipboard decoded) {
        // track() ends the transfer if the permission was revoked in the meantime.
        if (engine.track(sync.player()) != sync || !sync.isActiveTransfer(download)) {
            return;
        }
        try {
            engine.serializer.setPlayerClipboard(sync.player(), decoded.clipboard());
        } catch (RuntimeException e) {
            fail(sync, download, "clipboard_apply_failed", e);
            return;
        }
        sync.markDownloaded(
                decoded.clipboard(), download.session.getExpectedHash(), decoded.localHash());
        if (sync.endTransfer(download, SyncState.IDLE)) {
            download.release();
            download.progress.complete();
            engine.sendNow(sync, ProtocolCodec.encodeDownloadAck(download.id()));
            engine.logger.info("Clipboard synced for " + sync.name());
        }
    }

    /** Ends a download whose content this server can never use, so it is not requested again. */
    private void abandon(PlayerSync sync, Download download, Exception reason) {
        if (!engine.isActive(sync) || !sync.isActiveTransfer(download)) {
            return;
        }
        sync.ignoreRemote(download.session.getExpectedHash(),
                engine.serializer.getPlayerClipboard(sync.player()));
        if (!sync.endTransfer(download, SyncState.IDLE)) {
            return;
        }
        engine.warnUnreadable(sync, reason);
        download.release();
        download.progress.fail();
        engine.sendNow(sync, ProtocolCodec.encodeCancel(download.id(), "unreadable_clipboard"));
    }

    void onCancelled(PlayerSync sync, String id, String reason) {
        Request request = sync.transfer(Request.class, id);
        if (request != null) {
            if ("clipboard_not_found".equals(reason)) {
                sync.endTransfer(request, SyncState.IDLE);
            } else {
                engine.retryDownload(sync, request, reason);
            }
        }
        Download download = sync.transfer(Download.class, id);
        if (download != null) {
            fail(sync, download, reason);
        }
    }

    private void scheduleTimeout(PlayerSync sync, Download download) {
        long timeoutMs = engine.config.getSessionTimeoutMs();
        SchedulerUtil.runDelayedAsync(engine.plugin, () -> {
            if (!sync.isActiveTransfer(download) || download.session.isComplete()) {
                return;
            }
            if (download.session.isExpired(timeoutMs)) {
                fail(sync, download, "download_timeout");
            } else {
                scheduleTimeout(sync, download);
            }
        }, timeoutMs);
    }

    private void fail(PlayerSync sync, Download download, String reason) {
        fail(sync, download, reason, null);
    }

    /** @param cause only logged here; the proxy just learns the reason */
    private void fail(PlayerSync sync, Download download, String reason, Throwable cause) {
        if (engine.retryDownload(sync, download, cause == null ? reason : reason + ": " + cause)) {
            download.release();
            download.progress.fail();
            engine.send(sync, ProtocolCodec.encodeCancel(download.id(), reason));
        }
    }

    private final class Download implements Transfer {
        private final TransferSession session;
        private final ProgressHandle progress;

        private Download(TransferSession session, ProgressHandle progress) {
            this.session = session;
            this.progress = progress;
        }

        @Override
        public String id() {
            return session.getSessionId();
        }

        /** Called exactly once, by whoever removed the download from its player. */
        private void release() {
            memory.release(session.getTotalBytes());
            session.release();
        }

        @Override
        public void cancel() {
            release();
            progress.cancel();
        }
    }
}
