package dev.twme.worldeditsync.paper.sync;

import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import com.sk89q.worldedit.extent.clipboard.Clipboard;

import dev.twme.worldeditsync.common.Constants;
import dev.twme.worldeditsync.common.crypto.MessageCipher;
import dev.twme.worldeditsync.common.protocol.ProtocolCodec;
import dev.twme.worldeditsync.common.protocol.TransferMemoryBudget;
import dev.twme.worldeditsync.common.protocol.TransferSession;
import dev.twme.worldeditsync.paper.sync.PlayerSync.Transfer;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress.Operation;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress.ProgressHandle;
import dev.twme.worldeditsync.paper.util.SchedulerUtil;

/** Sends clipboards to the proxy: begin, ready, chunks, acknowledgement. */
final class ProxyUploads {

    private final ProxySyncEngine engine;
    private final MessageCipher cipher;
    private final TransferMemoryBudget memory;

    ProxyUploads(ProxySyncEngine engine, MessageCipher cipher, TransferMemoryBudget memory) {
        this.engine = engine;
        this.cipher = cipher;
        this.memory = memory;
    }

    void start(PlayerSync sync, Clipboard clipboard, byte[] data, String hash) {
        if (!engine.workers.submitFirst(() -> prepare(sync, clipboard, data, hash))) {
            sync.transition(SyncState.UPLOADING, SyncState.IDLE);
        }
    }

    private void prepare(PlayerSync sync, Clipboard clipboard, byte[] data, String hash) {
        int size = Math.addExact(data.length, MessageCipher.ENCRYPTION_OVERHEAD_BYTES);
        if (!memory.tryReserve(size)) {
            abort(sync, clipboard, "the transfer memory limit was reached");
            return;
        }
        Upload upload;
        try {
            upload = new Upload(clipboard, cipher.encrypt(data), hash,
                    engine.actionBar.begin(sync.player(), Operation.UPLOAD));
        } catch (RuntimeException | OutOfMemoryError e) {
            memory.release(size);
            abort(sync, clipboard, e.getMessage());
            return;
        }
        if (!sync.startTransfer(upload)) {
            upload.cancel();
            return;
        }
        engine.logger.info("Clipboard upload started for " + sync.name()
                + " (session: " + upload.id + ", " + data.length + " bytes)");
        engine.send(sync, ProtocolCodec.encodeUploadBegin(
                upload.id, upload.payload.length, upload.totalChunks, hash));
        scheduleTimeout(sync, upload);
    }

    private void abort(PlayerSync sync, Clipboard clipboard, String reason) {
        if (sync.recordFailure(clipboard).isFirst()) {
            engine.logger.warning("Clipboard upload for " + sync.name() + " was postponed: " + reason);
        }
        sync.transition(SyncState.UPLOADING, SyncState.IDLE);
    }

    void onReady(PlayerSync sync, String id) {
        Upload upload = sync.transfer(Upload.class, id);
        if (upload != null && upload.started.compareAndSet(false, true)) {
            pump(sync, upload);
        }
    }

    /** Sends the chunks of one interval and schedules the next one. */
    private void pump(PlayerSync sync, Upload upload) {
        // track() ends the transfer if the permission was revoked in the meantime.
        if (engine.track(sync.player()) != sync || !sync.isActiveTransfer(upload)) {
            return;
        }
        int chunkSize = engine.config.getChunkSize();
        int limit = Math.min(upload.totalChunks, upload.nextChunk + engine.config.getChunksPerPump());
        try {
            for (; upload.nextChunk < limit; upload.nextChunk++) {
                int offset = upload.nextChunk * chunkSize;
                engine.sendNow(sync, ProtocolCodec.encodeUploadChunk(upload.id, upload.nextChunk,
                        Arrays.copyOfRange(upload.payload, offset,
                                Math.min(upload.payload.length, offset + chunkSize))));
            }
        } catch (RuntimeException e) {
            fail(sync, upload, e.getMessage());
            return;
        }
        upload.lastActivityAt = System.currentTimeMillis();
        upload.progress.update((double) upload.nextChunk / upload.totalChunks);
        if (upload.nextChunk < upload.totalChunks) {
            SchedulerUtil.runDelayedOnEntityThread(engine.plugin, sync.player(),
                    () -> pump(sync, upload),
                    Math.max(1L, (engine.config.getChunkSendDelayMs() + 49L) / 50L));
        }
    }

    void onAcknowledged(PlayerSync sync, String id) {
        Upload upload = sync.transfer(Upload.class, id);
        if (upload == null) {
            return;
        }
        sync.markUploaded(upload.hash);
        if (sync.endTransfer(upload, SyncState.IDLE)) {
            upload.release();
            upload.progress.complete();
            engine.logger.info("Clipboard upload completed for " + sync.name() + " (session: " + id + ")");
        }
    }

    void onCancelled(PlayerSync sync, String id, String reason) {
        Upload upload = sync.transfer(Upload.class, id);
        if (upload != null) {
            fail(sync, upload, reason);
        }
    }

    private void scheduleTimeout(PlayerSync sync, Upload upload) {
        long timeoutMs = engine.config.getSessionTimeoutMs();
        SchedulerUtil.runDelayedAsync(engine.plugin, () -> {
            if (!sync.isActiveTransfer(upload)) {
                return;
            }
            if (System.currentTimeMillis() - upload.lastActivityAt < timeoutMs) {
                scheduleTimeout(sync, upload);
                return;
            }
            fail(sync, upload, "timed out");
            engine.send(sync, ProtocolCodec.encodeCancel(upload.id, "upload_timeout"));
        }, timeoutMs);
    }

    private void fail(PlayerSync sync, Upload upload, String reason) {
        long delayMs = sync.recordFailure(upload.clipboard).delayMs();
        if (sync.endTransfer(upload, SyncState.IDLE)) {
            upload.release();
            upload.progress.fail();
            engine.logger.warning("Clipboard upload failed for " + sync.name() + " (" + reason
                    + "); retrying in " + delayMs / 1_000L + " seconds.");
        }
    }

    private final class Upload implements Transfer {
        private final String id = UUID.randomUUID().toString();
        private final Clipboard clipboard;
        private final byte[] payload;
        private final int totalChunks;
        private final String hash;
        private final ProgressHandle progress;
        private final AtomicBoolean started = new AtomicBoolean();
        private volatile long lastActivityAt = System.currentTimeMillis();
        private int nextChunk;

        private Upload(Clipboard clipboard, byte[] payload, String hash, ProgressHandle progress) {
            this.clipboard = clipboard;
            this.payload = payload;
            this.totalChunks = TransferSession.chunkCount(payload.length, engine.config.getChunkSize());
            this.hash = hash;
            this.progress = progress;
        }

        @Override
        public String id() {
            return id;
        }

        /** Called exactly once, by whoever removed the upload from its player. */
        private void release() {
            memory.release(payload.length);
        }

        @Override
        public void cancel() {
            release();
            progress.cancel();
        }
    }
}
