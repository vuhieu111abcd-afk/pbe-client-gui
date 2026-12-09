package pbe;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.Iterator;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/** Single shared non-blocking NIO Selector multiplexer for all active game SocketChannels. */
public final class NioSocketMux {
    public interface Handler {
        void onPacket(Protocol.Packet packet) throws IOException;
        byte[] pollOutgoingFrame() throws IOException;
        void onWriteStallChanged(long writingSince);
        void onError(Throwable error);
    }

    public static final class Handle implements AutoCloseable {
        private final NioSocketMux mux;
        private final SocketChannel channel;
        private final Handler handler;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Object writeFlagLock = new Object();
        private boolean writeRequested;
        private boolean opWriteQueued;

        private SelectionKey key;
        private Protocol.Cipher cipher;
        private int rState = R_CMD;
        private int pendingCmd;
        private int hdrHave;
        private int hdrNeed;
        private long pendingLen;
        private byte[] payload;
        private int payloadPos;
        private ByteBuffer writeBuf;
        private long writingSince;

        private Handle(NioSocketMux mux, SocketChannel channel, Handler handler) {
            this.mux = mux;
            this.channel = channel;
            this.handler = handler;
        }

        public void setCipher(Protocol.Cipher cipher) {
            this.cipher = cipher;
        }

        public void requestWrite() {
            if (closed.get()) return;
            boolean needQueue = false;
            synchronized (writeFlagLock) {
                writeRequested = true;
                if (!opWriteQueued) {
                    opWriteQueued = true;
                    needQueue = true;
                }
            }
            if (needQueue) {
                mux.enqueueTask(() -> {
                    if (closed.get() || key == null || !key.isValid()) return;
                    key.interestOps(key.interestOps() | SelectionKey.OP_WRITE);
                });
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            try { channel.close(); } catch (IOException ignored) {}
            mux.enqueueTask(() -> {
                if (key != null) key.cancel();
                payload = null;
                writeBuf = null;
            });
        }
    }

    private static final int R_CMD = 0;
    private static final int R_LARGE_CMD = 1;
    private static final int R_LEN = 2;
    private static final int R_PAYLOAD = 3;
    private static final byte[] EMPTY_BYTES = new byte[0];

    public static final NioSocketMux SHARED = new NioSocketMux();

    private final Selector selector;
    private final ConcurrentLinkedQueue<Runnable> pendingTasks = new ConcurrentLinkedQueue<>();
    private final ByteBuffer readScratch = ByteBuffer.allocate(65536);

    private NioSocketMux() {
        try {
            this.selector = Selector.open();
        } catch (IOException e) {
            throw new IllegalStateException("Không khởi tạo được NIO Selector", e);
        }
        Thread t = new Thread(this::loop, "pbe-nio-mux");
        t.setDaemon(true);
        t.start();
    }

    public Handle register(SocketChannel channel, Handler handler) throws IOException {
        if (channel.isBlocking()) channel.configureBlocking(false);
        Handle handle = new Handle(this, channel, handler);
        enqueueTask(() -> {
            if (handle.closed.get() || !channel.isOpen()) return;
            try {
                int ops = SelectionKey.OP_READ;
                synchronized (handle.writeFlagLock) {
                    if (handle.writeRequested) {
                        ops |= SelectionKey.OP_WRITE;
                        handle.opWriteQueued = true;
                    }
                }
                handle.key = channel.register(selector, ops, handle);
            } catch (IOException e) {
                handle.close();
                handler.onError(e);
            }
        });
        return handle;
    }

    private void enqueueTask(Runnable task) {
        pendingTasks.add(task);
        selector.wakeup();
    }

    private void loop() {
        while (true) {
            try {
                drainTasks();
                selector.select(500L);
                drainTasks();
                Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                while (it.hasNext()) {
                    SelectionKey key = it.next();
                    it.remove();
                    Handle handle = (Handle) key.attachment();
                    if (handle == null || handle.closed.get() || !key.isValid()) {
                        key.cancel();
                        continue;
                    }
                    try {
                        if (key.isValid() && key.isReadable()) {
                            handleRead(handle);
                        }
                        if (key.isValid() && !handle.closed.get() && key.isWritable()) {
                            handleWrite(handle);
                        }
                    } catch (Throwable error) {
                        handle.close();
                        try {
                            handle.handler.onError(error);
                        } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private void drainTasks() {
        Runnable task;
        while ((task = pendingTasks.poll()) != null) {
            try { task.run(); } catch (Throwable ignored) {}
        }
    }

    private static int decryptUnsigned(Handle h, byte raw) {
        int u = raw & 0xFF;
        return h.cipher == null ? u : h.cipher.read(u);
    }

    private void handleRead(Handle h) throws IOException {
        for (int reads = 0; reads < 4 && !h.closed.get(); reads++) {
            readScratch.clear();
            int n = h.channel.read(readScratch);
            if (n < 0) throw new EOFException("Server đóng kết nối");
            if (n == 0) return;
            readScratch.flip();
            while (readScratch.hasRemaining() && !h.closed.get()) {
                switch (h.rState) {
                    case R_CMD -> {
                        h.pendingCmd = (byte) decryptUnsigned(h, readScratch.get());
                        if (h.pendingCmd == -32) {
                            if (h.cipher == null) throw new IOException("Large frame before handshake");
                            h.rState = R_LARGE_CMD;
                        } else {
                            h.rState = R_LEN;
                            h.hdrHave = 0;
                            h.hdrNeed = 2;
                            h.pendingLen = 0L;
                        }
                    }
                    case R_LARGE_CMD -> {
                        h.pendingCmd = (byte) decryptUnsigned(h, readScratch.get());
                        h.rState = R_LEN;
                        h.hdrHave = 0;
                        h.hdrNeed = 4;
                        h.pendingLen = 0L;
                    }
                    case R_LEN -> {
                        while (readScratch.hasRemaining() && h.hdrHave < h.hdrNeed) {
                            h.pendingLen = (h.pendingLen << 8) | decryptUnsigned(h, readScratch.get());
                            h.hdrHave++;
                        }
                        if (h.hdrHave == h.hdrNeed) {
                            if (h.pendingLen < 0 || h.pendingLen > Protocol.MAX_FRAME) {
                                throw new IOException("Frame exceeds " + Protocol.MAX_FRAME + " bytes");
                            }
                            int len = (int) h.pendingLen;
                            if (len == 0) {
                                h.rState = R_CMD;
                                h.handler.onPacket(new Protocol.Packet(h.pendingCmd, EMPTY_BYTES));
                            } else {
                                h.payload = new byte[len];
                                h.payloadPos = 0;
                                h.rState = R_PAYLOAD;
                            }
                        }
                    }
                    case R_PAYLOAD -> {
                        int rem = h.payload.length - h.payloadPos;
                        int take = Math.min(readScratch.remaining(), rem);
                        readScratch.get(h.payload, h.payloadPos, take);
                        if (h.cipher != null) {
                            for (int i = 0; i < take; i++) {
                                int idx = h.payloadPos + i;
                                h.payload[idx] = (byte) h.cipher.read(h.payload[idx]);
                            }
                        }
                        h.payloadPos += take;
                        if (h.payloadPos == h.payload.length) {
                            byte[] done = h.payload;
                            h.payload = null;
                            h.rState = R_CMD;
                            h.handler.onPacket(new Protocol.Packet(h.pendingCmd, done));
                        }
                    }
                }
            }
        }
    }

    private void handleWrite(Handle h) throws IOException {
        for (int frames = 0; frames < 16 && !h.closed.get(); frames++) {
            if (h.writeBuf == null || !h.writeBuf.hasRemaining()) {
                h.writeBuf = null;
                synchronized (h.writeFlagLock) {
                    h.writeRequested = false;
                }
                byte[] next = h.handler.pollOutgoingFrame();
                if (next == null) {
                    boolean retry;
                    synchronized (h.writeFlagLock) {
                        retry = h.writeRequested;
                        if (!retry) {
                            h.opWriteQueued = false;
                        }
                    }
                    if (!retry) {
                        if (h.key != null && h.key.isValid()) {
                            h.key.interestOps(h.key.interestOps() & ~SelectionKey.OP_WRITE);
                        }
                        if (h.writingSince != 0L) {
                            h.writingSince = 0L;
                            h.handler.onWriteStallChanged(0L);
                        }
                        return;
                    }
                    continue;
                }
                h.writeBuf = ByteBuffer.wrap(next);
            }
            h.channel.write(h.writeBuf);
            if (h.writeBuf.hasRemaining()) {
                if (h.writingSince == 0L) {
                    h.writingSince = System.currentTimeMillis();
                    h.handler.onWriteStallChanged(h.writingSince);
                }
                return;
            }
            h.writeBuf = null;
            if (h.writingSince != 0L) {
                h.writingSince = 0L;
                h.handler.onWriteStallChanged(0L);
            }
        }
    }
}
