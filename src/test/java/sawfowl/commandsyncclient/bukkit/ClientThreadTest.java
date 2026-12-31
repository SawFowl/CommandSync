package sawfowl.commandsyncclient.bukkit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static sawfowl.commandsyncserver.velocity.ClientListenerTest.await;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;

class ClientThreadTest {
	private CSC plugin;
	private ClientThread client;
	private final List<FakeProxy> proxies = new ArrayList<>();
	private final List<String> dispatched = new CopyOnWriteArrayList<>();

	@BeforeEach
	void setup() {
		plugin = mock(CSC.class);
		plugin.oq = Collections.synchronizedList(new ArrayList<>());
		plugin.qc = 0;
		plugin.spacer = "@#@";
		java.util.logging.Logger logger = java.util.logging.Logger.getAnonymousLogger();
		logger.setLevel(java.util.logging.Level.OFF);
		when(plugin.getLogger()).thenReturn(logger);
	}

	@AfterEach
	void stop() throws Exception {
		if (client != null) { client.shutdown(); client.join(2000); assertFalse(client.isAlive()); }
		for (FakeProxy proxy : proxies) proxy.close();
	}

	private FakeProxy proxy(String address, int port, boolean silent) throws Exception {
		FakeProxy proxy = new FakeProxy(address, port, silent);
		proxies.add(proxy);
		return proxy;
	}

	private void start(int port, ClientThread.Resolver resolver) {
		client = new ClientThread(plugin, "proxy.example.invalid", port, 50, "backend",
				"local-test-password", 30, 200, resolver, dispatched::add);
		client.start();
	}

	@Test
	void constructorDoesNotResolveOrConnectOnServerThread() {
		AtomicInteger attempts = new AtomicInteger();
		client = new ClientThread(plugin, "unavailable.invalid", 12345, 50, "backend", "test",
				30, 200, host -> { attempts.incrementAndGet(); throw new UnknownHostException(); }, dispatched::add);
		assertEquals(0, attempts.get());
		assertFalse(client.isAlive());
	}

	@Test
	void dnsUnavailableAtStartupRecoversWithoutBackendRestart() throws Exception {
		FakeProxy proxy = proxy("127.0.0.1", 0, false);
		AtomicInteger attempts = new AtomicInteger();
		start(proxy.port(), host -> {
			if (attempts.incrementAndGet() <= 2) throw new UnknownHostException("temporary failure");
			return InetAddress.getLoopbackAddress();
		});
		await(() -> proxy.authenticated.get() == 1);
		assertTrue(attempts.get() >= 3);
		assertTrue(client.isAlive());
	}

	@Test
	void backendCanStartBeforeProxyAndConnectLater() throws Exception {
		int port;
		try (ServerSocket reserve = new ServerSocket(0)) { port = reserve.getLocalPort(); }
		AtomicInteger attempts = new AtomicInteger();
		start(port, host -> { attempts.incrementAndGet(); return InetAddress.getLoopbackAddress(); });
		await(() -> attempts.get() >= 2);
		FakeProxy proxy = proxy("127.0.0.1", port, false);
		await(() -> proxy.authenticated.get() == 1);
		assertTrue(client.isAlive());
	}

	@Test
	void proxyRestartReconnectsAndDeliversCommands() throws Exception {
		FakeProxy first = proxy("127.0.0.1", 0, false);
		start(first.port(), host -> InetAddress.getLoopbackAddress());
		await(() -> first.authenticated.get() == 1);
		int port = first.port(); first.close();
		FakeProxy next = proxy("127.0.0.1", port, false);
		await(() -> next.authenticated.get() == 1);
		plugin.oq.add("console@#@all@#@help+COMMANDSYNC_RECONNECT_TEST");
		await(() -> next.received.contains("console@#@all@#@help+COMMANDSYNC_RECONNECT_TEST"));
		await(() -> dispatched.contains("help COMMANDSYNC_RECONNECT_TEST"));
		assertTrue(client.isAlive());
	}

	@Test
	void changedProxyAddressIsResolvedAgain() throws Exception {
		FakeProxy first = proxy("127.0.0.1", 0, false);
		AtomicReference<InetAddress> address = new AtomicReference<>(InetAddress.getByName("127.0.0.1"));
		start(first.port(), host -> address.get());
		await(() -> first.authenticated.get() == 1);
		int port = first.port(); first.close();
		address.set(InetAddress.getByName("127.0.0.2"));
		FakeProxy next = proxy("127.0.0.2", port, false);
		await(() -> next.authenticated.get() == 1);
	}

	@Test
	void silentHandshakeTimesOutAndLaterProxyRecovers() throws Exception {
		FakeProxy first = proxy("127.0.0.1", 0, true);
		start(first.port(), host -> InetAddress.getLoopbackAddress());
		await(() -> first.accepted.get() >= 2);
		int port = first.port(); first.close();
		FakeProxy next = proxy("127.0.0.1", port, false);
		await(() -> next.authenticated.get() == 1);
	}

	private static class FakeProxy implements AutoCloseable {
		final ServerSocket server = new ServerSocket();
		final List<Socket> sockets = new CopyOnWriteArrayList<>();
		final AtomicInteger accepted = new AtomicInteger();
		final AtomicInteger authenticated = new AtomicInteger();
		final List<String> received = new CopyOnWriteArrayList<>();
		FakeProxy(String address, int port, boolean silent) throws Exception {
			server.setReuseAddress(true);
			server.bind(new InetSocketAddress(InetAddress.getByName(address), port));
			Thread thread = new Thread(() -> {
				while (!server.isClosed()) {
					try {
						Socket socket = server.accept(); sockets.add(socket); accepted.incrementAndGet();
						if (silent) continue;
						BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
						PrintWriter out = new PrintWriter(socket.getOutputStream(), true);
						assertEquals("backend", in.readLine()); out.println("y");
						assertEquals("local-test-password", in.readLine()); out.println("y");
						assertEquals("2.5", in.readLine()); out.println("y"); authenticated.incrementAndGet();
						String line;
						while ((line = in.readLine()) != null) {
							if (!line.equals("heartbeat")) received.add(line);
							out.println(line);
						}
					} catch (IOException ignored) { }
				}
			}, "CommandSync-test-proxy");
			thread.setDaemon(true); thread.start();
		}
		int port() { return server.getLocalPort(); }
		public void close() throws IOException {
			for (Socket socket : sockets) socket.close();
			server.close();
		}
	}
}
