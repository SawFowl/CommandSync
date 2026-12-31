package sawfowl.commandsyncserver.velocity;

import java.io.IOException;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Handshakes cannot crash or block the single accept thread. */
public class ClientListener extends Thread {
	private final CSS plugin;
	private final int heartbeat;
	private final String pass;
	private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
	private final Set<ClientHandler> handlers = ConcurrentHashMap.newKeySet();
	private final ThreadPoolExecutor handshakes;
	private volatile boolean running = true;
	private final int timeoutMillis;

	public ClientListener(CSS plugin, Integer heartbeat, String pass) {
		this(plugin, heartbeat, pass, 5000);
	}

	ClientListener(CSS plugin, int heartbeat, String pass, int timeoutMillis) {
		super("CommandSync-Velocity-listener");
		this.plugin = plugin;
		this.heartbeat = Math.max(50, heartbeat);
		this.pass = pass;
		this.timeoutMillis = timeoutMillis;
		setDaemon(true);
		handshakes = new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS,
				new ArrayBlockingQueue<>(16), task -> {
					Thread thread = new Thread(task, "CommandSync-handshake");
					thread.setDaemon(true);
					return thread;
				});
	}

	@Override
	public void run() {
		while (running && !plugin.server.isClosed()) {
			try {
				Socket socket = plugin.server.accept();
				sockets.add(socket);
				try {
					handshakes.execute(() -> authenticate(socket));
				} catch (RejectedExecutionException full) {
					release(socket);
				}
			} catch (IOException failure) {
				if (running && !plugin.server.isClosed()) {
					plugin.getLoger().warn("CommandSync accept failed (" + failure.getClass().getSimpleName() + ").");
				}
			}
		}
	}

	private void authenticate(Socket socket) {
		boolean handedOver = false;
		try {
			socket.setSoTimeout(timeoutMillis);
			ClientHandler handler = new ClientHandler(plugin, socket, heartbeat, pass);
			if (!handler.isAuthenticated() || !running) return;
			handler.setDaemon(true);
			handler.setName("CommandSync-Velocity-client");
			handlers.add(handler);
			handler.onDisconnect(() -> {
				handlers.remove(handler);
				sockets.remove(socket);
			});
			handler.start();
			handedOver = true;
		} catch (IOException | RuntimeException failure) {
			if (running) plugin.getLoger().warn("CommandSync incomplete handshake closed ("
					+ failure.getClass().getSimpleName() + ").");
		} finally {
			if (!handedOver) release(socket);
		}
	}

	private void release(Socket socket) {
		sockets.remove(socket);
		try { socket.close(); } catch (IOException ignored) { }
	}

	public void shutdown() {
		running = false;
		try { plugin.server.close(); } catch (IOException ignored) { }
		for (Socket socket : sockets) release(socket);
		for (ClientHandler handler : handlers) handler.interrupt();
		handshakes.shutdownNow();
		interrupt();
		try {
			handshakes.awaitTermination(2, TimeUnit.SECONDS);
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
			for (ClientHandler handler : handlers) {
				long remaining = deadline - System.nanoTime();
				if (remaining <= 0) break;
				handler.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
			}
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		}
	}
}
