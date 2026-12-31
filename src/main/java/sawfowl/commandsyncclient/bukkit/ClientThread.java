package sawfowl.commandsyncclient.bukkit;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.function.Consumer;

import org.bukkit.Bukkit;

/** A missing proxy must never prevent Bukkit from completing its startup. */
public class ClientThread extends Thread {
	private final CSC plugin;
	private final String host;
	private final int port;
	private final int heartbeat;
	private final String name;
	private final String pass;
	private volatile boolean running = true;
	private volatile Socket socket;
	private PrintWriter out;
	private BufferedReader in;
	private final long retryMillis;
	private final int timeoutMillis;
	@FunctionalInterface
	interface Resolver { InetAddress resolve(String host) throws IOException; }
	private final Resolver resolver;
	private final Consumer<String> dispatch;

	public ClientThread(CSC plugin, InetAddress ip, Integer port, Integer heartbeat, String name, String pass) {
		this(plugin, ip.getHostName(), port, heartbeat, name, pass);
	}

	public ClientThread(CSC plugin, String host, Integer port, Integer heartbeat, String name, String pass) {
		this(plugin, host, port, heartbeat, name, pass, 10000, 5000);
	}

	ClientThread(CSC plugin, String host, int port, int heartbeat, String name, String pass,
			long retryMillis, int timeoutMillis) {
		this(plugin, host, port, heartbeat, name, pass, retryMillis, timeoutMillis,
				InetAddress::getByName, command -> Bukkit.getScheduler().runTaskLater(plugin, () -> {
					if (plugin.isEnabled()) Bukkit.getServer().dispatchCommand(Bukkit.getConsoleSender(), command);
				}, 0));
	}

	ClientThread(CSC plugin, String host, int port, int heartbeat, String name, String pass,
			long retryMillis, int timeoutMillis, Resolver resolver, Consumer<String> dispatch) {
		super("CommandSync-Bukkit-connection");
		this.plugin = plugin;
		this.host = host;
		this.port = port;
		this.heartbeat = Math.max(50, heartbeat);
		this.name = name;
		this.pass = pass;
		this.retryMillis = retryMillis;
		this.timeoutMillis = timeoutMillis;
		this.resolver = resolver;
		this.dispatch = dispatch;
		setDaemon(true);
	}

	@Override
	public void run() {
		while (running && !isInterrupted()) {
			try {
				connect();
				while (running && !isInterrupted()) {
					out.println("heartbeat");
					checkWrite();
					int size = plugin.oq.size();
					for (int i = plugin.qc; i < size; i++) {
						String output = plugin.oq.get(i);
						out.println(output);
						checkWrite();
						plugin.qc = i + 1;
						logCommand("SentOutput", socket.getInetAddress().getHostName(), String.valueOf(port), output);
					}
					while (in.ready()) {
						String input = in.readLine();
						if (input == null) throw new EOFException("Proxy disconnected");
						if (input.equals("heartbeat")) continue;
						logCommand("ReceivedInput", socket.getInetAddress().getHostName(), String.valueOf(port), input);
						String[] data = input.split(plugin.spacer);
						if (data.length < 3 || !data[0].equals("console")) continue;
						String command = data[2].replace("+", " ");
						dispatch.accept(command);
						logCommand("RanCommand", command);
					}
					Thread.sleep(heartbeat);
				}
			} catch (InterruptedException interrupted) {
				interrupt();
			} catch (IOException failure) {
				if (running) plugin.getLogger().warning("CommandSync proxy unavailable ("
						+ failure.getClass().getSimpleName() + "); retrying in " + retryMillis + " ms.");
			} finally {
				closeSocket();
			}
			if (running && !isInterrupted()) {
				try { Thread.sleep(retryMillis); }
				catch (InterruptedException interrupted) { interrupt(); }
			}
		}
	}

	private void connect() throws IOException {
		// Resolve on EVERY attempt, including after a Docker address change.
		InetAddress address = resolver.resolve(host);
		if (!running) throw new IOException("Plugin stopping");
		Socket candidate = new Socket();
		socket = candidate;
		candidate.connect(new InetSocketAddress(address, port), timeoutMillis);
		candidate.setSoTimeout(timeoutMillis);
		out = new PrintWriter(candidate.getOutputStream(), true);
		in = new BufferedReader(new InputStreamReader(candidate.getInputStream()));
		out.println(name);
		requireAcknowledgement();
		out.println(pass);
		requireAcknowledgement();
		out.println("2.5");
		requireAcknowledgement();
		checkWrite();
		plugin.getLogger().info("CommandSync connected to proxy as " + name + ".");
	}

	private void requireAcknowledgement() throws IOException {
		if (!"y".equals(in.readLine())) throw new IOException("Proxy handshake rejected or closed");
	}

	private void logCommand(String key, String... args) {
		Locale locale = plugin.getLocale();
		if (running && locale != null) Bukkit.getConsoleSender().sendMessage(locale.getString(key, args));
	}

	private void checkWrite() throws IOException {
		if (out.checkError()) throw new IOException("Proxy connection lost");
	}

	private void closeSocket() {
		Socket current = socket;
		if (current != null) {
			try { current.close(); } catch (IOException ignored) { }
		}
	}

	public void shutdown() {
		running = false;
		interrupt();
		closeSocket();
	}
}
