package sawfowl.commandsyncserver.velocity;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import com.velocitypowered.api.proxy.Player;

public class ClientHandler extends Thread {

	private CSS plugin;
	private Socket socket;
    private PrintWriter out;
    private BufferedReader in;
    private Integer heartbeat = 0;
    private String name;
    private String pass;
    private String version = "2.5";
	private boolean authenticated;
	private Runnable disconnected = () -> { };
	public boolean isAuthenticated() { return authenticated; }
	void onDisconnect(Runnable callback) { disconnected = callback; }
	private String readRequired() throws IOException {
		String line = in.readLine();
		if (line == null || line.isEmpty()) throw new EOFException("Incomplete handshake");
		return line;
	}

	public ClientHandler(CSS plugin, Socket socket, Integer heartbeat, String pass) throws IOException {
		this.plugin = plugin;
		this.socket = socket;
		this.heartbeat = heartbeat;
		this.pass = pass;
		out = new PrintWriter(socket.getOutputStream(), true);
		in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
		plugin.getLoger().info(plugin.getLocale().getString("BungeeConnect", true, socket.getInetAddress().getHostName(), String.valueOf(socket.getPort())));
		name = readRequired();
		if(plugin.c.contains(name)) {
			plugin.getLoger().info(plugin.getLocale().getString("NameErrorBungee", true, socket.getInetAddress().getHostName(), String.valueOf(socket.getPort()), name));
		    out.println("n");
		    socket.close();
		    return;
		}
		out.println("y");
		if(!readRequired().equals(this.pass)) {
			plugin.getLoger().info(plugin.getLocale().getString("PassError", true, socket.getInetAddress().getHostName(), String.valueOf(socket.getPort()), name));
			out.println("n");
			socket.close();
			return;
		}
		out.println("y");
		String version = readRequired();
		if(!version.equals(this.version)) {
			plugin.getLoger().info(plugin.getLocale().getString("VersionErrorBungee", true, socket.getInetAddress().getHostName(), String.valueOf(socket.getPort()), name, version, this.version));
		    out.println("n");
		    out.println(this.version);
		    socket.close();
		    return;
		}
		// Claim only after authentication, atomically across concurrent handshakes.
		if (!plugin.c.add(name)) {
			out.println("n");
			socket.close();
			return;
		}
		plugin.qc.putIfAbsent(name, 0);
		authenticated = true;
		out.println("y");
		plugin.getLoger().info(plugin.getLocale().getString("ConnectFrom", true, socket.getInetAddress().getHostName(), String.valueOf(socket.getPort()), name));
	}

	public void run() {
		if (!authenticated) return;
		try {
		while(!isInterrupted() && !socket.isClosed()) {
			try {
				out.println("heartbeat");
				if(out.checkError()) {
					plugin.getLoger().info(plugin.getLocale().getString("Disconect", true, socket.getInetAddress().getHostName(), String.valueOf(socket.getPort()), name));
					return;
				}
				while(in.ready()) {
					String input = in.readLine();
					if (input == null) throw new EOFException("Client disconnected");
					if(!input.equals("heartbeat")) {
						plugin.getLoger().info(plugin.getLocale().getString("BungeeInput", true, socket.getInetAddress().getHostName(), String.valueOf(socket.getPort()), name, input));
						String[] data = input.split(plugin.spacer);
						if (data.length < 3 || (data[1].equals("single") && data.length < 4)) continue;
						if(data[0].equals("player")) {
							String command = "/" + data[2].replaceAll("\\+", " ");
							if(data[1].equals("single")) {
								String name = data[3];
								Boolean found = false;
								Optional<Player> player = plugin.getProxyServer().getAllPlayers().stream().filter(p -> (name.equals(p.getUsername()))).findFirst();
								if(player.isPresent()) {
									player.get().spoofChatInput(command);
									plugin.getLoger().info(plugin.getLocale().getString("BungeeRanPlayerSingle", true, command, name));
									found = true;
								}
								if(!found) {
									if(plugin.pq.containsKey(name)) {
										List<String> commands = plugin.pq.get(name);
										commands.add(command);
										plugin.pq.put(name, commands);
									} else {
										plugin.pq.put(name, new ArrayList<String>(Arrays.asList(command)));
									}
									plugin.getLoger().info(plugin.getLocale().getString("BungeeRanPlayerOffline", true, name, command));
								}
							} else if(data[1].equals("all")) {
								for(Player player : plugin.getProxyServer().getAllPlayers()) {
									player.spoofChatInput(command);
								}
								plugin.getLoger().info(plugin.getLocale().getString("BungeeRanAll", true, command));
							}
						} else {
							if(data[1].equals("bungee") || data[1].equals("proxy")) {
								String command = data[2].replaceAll("\\+", " ");
								plugin.getProxyServer().getCommandManager().executeAsync(plugin.getProxyServer().getConsoleCommandSource(), command);
								plugin.getLoger().info(plugin.getLocale().getString("BungeeRanServer", true, command));
							} else {
								plugin.oq.add(input);
							}
						}
					}
				}
				Integer size = plugin.oq.size();
				Integer count = plugin.qc.get(name);
				if(size > count) {
					for(int i = count; i < size; i++) {
						count++;
						String output = plugin.oq.get(i);
						String[] data = output.split(plugin.spacer);
						boolean playerFilter = data.length > 3 && data[0].equals("console") && data[data.length - 1].equals("player") && output.contains("+");
						String playerName = playerFilter ? data[2].split("\\+")[0] : "";
						Optional<Player> player = playerFilter ? plugin.getProxyServer().getAllPlayers().stream().filter(p -> (playerName.equals(p.getUsername()))).findFirst() : Optional.empty();
						boolean singlePlayer = player.isPresent() && player.get().isActive() && player.get().getCurrentServer().isPresent() && player.get().getCurrentServer().get().getServerInfo().getName().equals(name);
						boolean single = data[1].equals("single") || singlePlayer;
						if(single) {
							if(data[3].equals(name)) {
								send(output);
							} else if(singlePlayer) {
								send(output.split(plugin.spacer + "player")[0].replaceFirst(playerName + "\\+", "") + plugin.spacer + name);
							}
						} else {
							send(output);
						}
					}
					plugin.qc.put(name, count);
				}
				sleep(heartbeat);
			} catch(Exception e) {
				break;
			}
		}
		} finally {
			plugin.c.remove(name);
			try { socket.close(); } catch (IOException ignored) { }
			disconnected.run();
		}
	}

	private void send(String output) {
		out.println(output);
		plugin.getLoger().info(plugin.getLocale().getString("BungeeSentOutput", true, socket.getInetAddress().getHostName(), String.valueOf(socket.getPort()), name, output));
	}
}
