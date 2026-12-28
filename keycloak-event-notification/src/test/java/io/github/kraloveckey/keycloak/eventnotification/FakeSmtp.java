package io.github.kraloveckey.keycloak.eventnotification;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Takes e-mails and keeps them, unless it plays a broken mail server. */
class FakeSmtp {

	final List<String> mails = new CopyOnWriteArrayList<>();
	volatile boolean broken;
	private final ServerSocket server;

	FakeSmtp(int port) throws IOException {
		server = new ServerSocket(port);
		Thread.ofVirtual().start(() -> {
			while (!server.isClosed()) {
				try {
					Socket client = server.accept();
					Thread.ofVirtual().start(() -> serve(client));
				} catch (IOException e) {
					return;
				}
			}
		});
	}

	int port() {
		return server.getLocalPort();
	}

	void stop() throws IOException {
		server.close();
	}

	private void serve(Socket client) {
		try (client; BufferedReader in = new BufferedReader(
				new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8)); OutputStream out = client.getOutputStream()) {
			say(out, "220 fake");
			StringBuilder mail = new StringBuilder();
			for (String line = in.readLine(); line != null; line = in.readLine()) {
				String command = line.toUpperCase();
				if (command.startsWith("RCPT")) {
					mail.append(line).append('\n');
					say(out, broken ? "451 try later" : "250 ok");
				} else if (command.equals("DATA")) {
					say(out, "354 go on");
					for (line = in.readLine(); !line.equals("."); line = in.readLine()) {
						mail.append(line).append('\n');
					}
					mails.add(decode(mail.toString()));
					mail.setLength(0);
					say(out, "250 ok");
				} else if (command.equals("QUIT")) {
					say(out, "221 bye");
					return;
				} else {
					say(out, "250 ok");
				}
			}
		} catch (IOException e) {
			// the client went away
		}
	}

	private static void say(OutputStream out, String text) throws IOException {
		out.write((text + "\r\n").getBytes(StandardCharsets.US_ASCII));
		out.flush();
	}

	/** Quoted-printable and base64 parts and headers, good enough for assertions. */
	private static String decode(String mail) {
		Matcher base64 = Pattern.compile("(?s)(Content-Transfer-Encoding: base64.*?\n\n)([A-Za-z0-9+/=\n]+)").matcher(mail);
		String text = base64.replaceAll(part -> Matcher.quoteReplacement(part.group(1)
				+ new String(Base64.getMimeDecoder().decode(part.group(2)), StandardCharsets.UTF_8)));
		return text.replace("=\n", "").replace("=3D", "=").replace("=20", " ");
	}
}
