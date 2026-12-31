package sawfowl.commandsyncserver.velocity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.*;
import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import sawfowl.logger.Logger;

public class ClientListenerTest {
	private CSS plugin;
	private ClientListener listener;
	private final List<Socket> clients = new ArrayList<>();

	@BeforeEach
	void start() throws Exception {
		plugin = mock(CSS.class);
		plugin.c = Collections.synchronizedSet(new HashSet<>());
		plugin.oq = Collections.synchronizedList(new ArrayList<>());
		plugin.qc = Collections.synchronizedMap(new HashMap<>());
		plugin.pq = Collections.synchronizedMap(new HashMap<>());
		plugin.spacer = "@#@";
		when(plugin.getLoger()).thenReturn(mock(Logger.class));
		when(plugin.getLocale()).thenReturn(mock(Locale.class));
		plugin.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
		listener = new ClientListener(plugin, 50, "local-test-password", 250);
		listener.start();
	}

	@AfterEach
	void stop() throws Exception {
		listener.shutdown();
		listener.join(2000);
		for (Socket socket : clients) socket.close();
		assertFalse(listener.isAlive());
	}

	private Socket connect() throws Exception {
		Socket socket = new Socket(InetAddress.getLoopbackAddress(), plugin.server.getLocalPort());
		socket.setSoTimeout(2000);
		clients.add(socket);
		return socket;
	}

	private BufferedReader login(Socket socket, String name) throws Exception {
		BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
		PrintWriter out = new PrintWriter(socket.getOutputStream(), true);
		out.println(name); assertEquals("y", in.readLine());
		out.println("local-test-password"); assertEquals("y", in.readLine());
		out.println("2.5"); assertEquals("y", in.readLine());
		return in;
	}

	public static void await(BooleanSupplier condition) {
		assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
			while (!condition.getAsBoolean()) TimeUnit.MILLISECONDS.sleep(10);
		});
	}

	@Test
	void incompleteHandshakesDoNotKillListener() throws Exception {
		for (int stage = 0; stage < 3; stage++) {
			Socket broken = connect();
			BufferedReader in = new BufferedReader(new InputStreamReader(broken.getInputStream()));
			PrintWriter out = new PrintWriter(broken.getOutputStream(), true);
			if (stage >= 1) { out.println("broken"); assertEquals("y", in.readLine()); }
			if (stage >= 2) { out.println("local-test-password"); assertEquals("y", in.readLine()); }
			broken.close();
		}
		Socket valid = connect(); login(valid, "backend");
		assertTrue(listener.isAlive());
		assertTrue(plugin.c.contains("backend"));
		new PrintWriter(valid.getOutputStream(), true).println("console@#@all@#@help+COMMANDSYNC_TEST");
		await(() -> plugin.oq.contains("console@#@all@#@help+COMMANDSYNC_TEST"));
	}

	@Test
	void idleHandshakeDoesNotBlockAnotherBackendAndTimesOut() throws Exception {
		Socket idle = connect();
		Socket valid = connect(); login(valid, "backend");
		assertEquals(-1, idle.getInputStream().read());
		assertTrue(listener.isAlive());
	}

	@Test
	void incorrectPasswordCannotRegisterBackend() throws Exception {
		Socket socket = connect();
		BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
		PrintWriter out = new PrintWriter(socket.getOutputStream(), true);
		out.println("backend"); assertEquals("y", in.readLine());
		out.println("incorrect"); assertEquals("n", in.readLine());
		assertFalse(plugin.c.contains("backend"));
		login(connect(), "backend");
	}

	@Test
	void unsupportedProtocolCannotRegisterBackend() throws Exception {
		Socket socket = connect();
		BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
		PrintWriter out = new PrintWriter(socket.getOutputStream(), true);
		out.println("backend"); assertEquals("y", in.readLine());
		out.println("local-test-password"); assertEquals("y", in.readLine());
		out.println("unsupported"); assertEquals("n", in.readLine());
		assertFalse(plugin.c.contains("backend"));
	}

	@Test
	void duplicateNameDoesNotDisconnectOriginalSession() throws Exception {
		Socket first = connect(); login(first, "backend");
		Socket duplicate = connect();
		new PrintWriter(duplicate.getOutputStream(), true).println("backend");
		assertEquals("n", new BufferedReader(new InputStreamReader(duplicate.getInputStream())).readLine());
		assertTrue(plugin.c.contains("backend"));
		new PrintWriter(first.getOutputStream(), true).println("console@#@all@#@help+original");
		await(() -> plugin.oq.contains("console@#@all@#@help+original"));
	}

	@Test
	void disconnectedSessionReleasesNameForReconnect() throws Exception {
		Socket first = connect(); login(first, "backend");
		first.close();
		await(() -> !plugin.c.contains("backend"));
		login(connect(), "backend");
		assertTrue(plugin.c.contains("backend"));
	}
}
