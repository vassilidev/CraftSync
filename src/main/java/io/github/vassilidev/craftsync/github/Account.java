package io.github.vassilidev.craftsync.github;

import static io.github.vassilidev.craftsync.CraftSync.LOG;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.vassilidev.craftsync.CraftSync;
import io.github.vassilidev.craftsync.sync.Message;
import io.github.vassilidev.craftsync.sync.Storage;
import io.github.vassilidev.craftsync.sync.SyncException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.BooleanSupplier;
import net.fabricmc.loader.api.FabricLoader;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.jspecify.annotations.Nullable;

/** The player's GitHub account: device-flow login, the private repository the worlds live in, and the REST calls git can't make. */
public final class Account {
	private static final String REPO_NAME = "craftsync-worlds";
	// Moves a branch only if it still points where expected: GitHub checks and moves it in one step, unlike a REST PATCH.
	private static final String MOVE_REF = "mutation($repo: ID!, $ref: GitRefname!, $before: GitObjectID!, $after: GitObjectID!) {"
		+ " updateRefs(input: {repositoryId: $repo, refUpdates: [{name: $ref, beforeOid: $before, afterOid: $after, force: true}]})"
		+ " { clientMutationId } }";

	// Outside the game folder: modpack exports often include config/, and the token opens the worlds repository.
	private static final Path FILE = dataDir().resolve("account.json");
	private static final Path OLD_FILE = FabricLoader.getInstance().getConfigDir().resolve("craftsync.json");
	private static final Path CLIENT_ID_FILE = FabricLoader.getInstance().getConfigDir().resolve("craftsync-client-id.txt");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final HttpClient HTTP = HttpClient.newBuilder()
		.connectTimeout(Duration.ofSeconds(15))
		.followRedirects(HttpClient.Redirect.NORMAL)
		.build();

	// Renewed a little before GitHub's own expiry, so a long upload never starts with a token about to die.
	private static final long RENEW_MARGIN_MS = 10 * 60 * 1000;

	// The id stays when the account is renamed; logins saved before 0.2.5 get it from refresh().
	// A GitHub App's token expires (at {@code expires}, 0 for never) and {@code refresh} gets the next one.
	private record Saved(String token, String login, @Nullable Long id, @Nullable String refresh, long expires) {}

	private static final class Token extends UsernamePasswordCredentialsProvider {
		private final String token;

		Token(String token) {
			super("x-access-token", token);
			this.token = token;
		}
	}

	public record DeviceCode(String deviceCode, String userCode, String uri, int interval) {}

	// A login CraftSync no longer accepts, dropped at startup: said once to the player.
	private static volatile boolean dropped;
	private static volatile @Nullable Saved current = load();

	/** The worlds repository, as the sync engine sees it. */
	public static final Storage STORAGE = new Storage() {
		@Override
		public boolean connected() {
			return Account.connected();
		}

		@Override
		public @Nullable String accountId() {
			Saved saved = current;
			return saved == null || saved.id() == null ? null : saved.id().toString();
		}

		@Override
		public String url() throws IOException {
			// Every git call starts here, on the sync thread: a login saved before 0.2.5 learns its account id before any upload.
			Saved saved = current;
			if (saved != null && saved.id() == null) {
				refresh();
			}
			return "https://github.com/" + saved().login() + "/" + REPO_NAME + ".git";
		}

		@Override
		public CredentialsProvider credentials() throws IOException {
			return new Token(saved().token());
		}

		@Override
		public boolean pruneHistory(String branch, int keep, int max) throws IOException {
			return Account.pruneHistory(branch, keep, max);
		}

		@Override
		public List<Commit> history(String branch, int max) throws IOException {
			return Account.history(branch, max);
		}

		@Override
		public @Nullable String restore(String branch, String version, String head, byte[] info, String message) throws IOException {
			return Account.restore(branch, version, head, info, message);
		}

		@Override
		public byte @Nullable [] readFile(String ref, String path) throws IOException {
			return Account.readFile(ref, path);
		}

		@Override
		public IOException refused(@Nullable CredentialsProvider used) {
			return expired(used instanceof Token token ? token.token : null);
		}
	};

	private Account() {}

	public static boolean connected() {
		return current != null;
	}

	public static String login() {
		Saved saved = current;
		return saved == null ? "" : saved.login();
	}

	/** Read once per use: another thread may log out in between, and token and login must come from the same login. */
	private static Saved saved() throws IOException {
		Saved saved = current;
		if (saved == null) {
			throw new SyncException(new Message("craftsync.error.session"), SyncException.Next.FIX_IN_MENU);
		}
		return saved.expires() == 0 || System.currentTimeMillis() < saved.expires() - RENEW_MARGIN_MS ? saved : renew(saved);
	}

	/** Gets the next token of a GitHub App login. A refresh token works only once, so it is spent by one thread at a time. */
	private static synchronized Saved renew(Saved old) throws IOException {
		Saved now = current;
		if (now == null) {
			throw new SyncException(new Message("craftsync.error.session"), SyncException.Next.FIX_IN_MENU);
		}
		if (now != old) {
			return now;
		}
		if (renewedElsewhere(old)) {
			return current;
		}
		JsonObject o = old.refresh() == null ? new JsonObject() : form("https://github.com/login/oauth/access_token",
			"client_id=" + enc(clientId()) + "&grant_type=refresh_token&refresh_token=" + enc(old.refresh()));
		if (!o.has("access_token")) {
			// Another game sharing this login may have spent the refresh token a moment ago.
			if (renewedElsewhere(old)) {
				return current;
			}
			LOG.warn("GitHub refused to renew the login: {}", o.has("error") ? o.get("error").getAsString() : "no refresh token");
			throw expired(old.token());
		}
		Saved renewed = granted(o, old.login(), old.id());
		save(renewed);
		current = renewed;
		return renewed;
	}

	/** True, and adopted, when the saved login holds another token: renewed by another game on this computer. */
	private static boolean renewedElsewhere(Saved old) {
		Saved disk = read();
		if (disk == null || disk.token().equals(old.token())) {
			return false;
		}
		current = disk;
		return true;
	}

	private static Saved granted(JsonObject o, String login, @Nullable Long id) {
		long expires = o.has("expires_in") ? System.currentTimeMillis() + o.get("expires_in").getAsLong() * 1000 : 0;
		String refresh = o.has("refresh_token") ? o.get("refresh_token").getAsString() : null;
		return new Saved(o.get("access_token").getAsString(), login, id, refresh, expires);
	}

	/** Only for a Client ID pasted in game: a build with its own keeps it. */
	public static boolean canChangeClientId() {
		return builtInClientId().isBlank();
	}

	public static boolean hasClientId() {
		return !clientId().isBlank();
	}

	/**
	 * A GitHub App's Client ID, the only kind accepted: the app is installed on the worlds repository alone, so its token
	 * reaches nothing else. Checked on what the setup screen picks up from the clipboard too, which may hold a password.
	 */
	public static boolean looksLikeClientId(String value) {
		return value.strip().matches("Iv23li[A-Za-z0-9]{14}|Iv1\\.[0-9a-f]{16}");
	}

	public static void setClientId(String value) throws IOException {
		Files.writeString(CLIENT_ID_FILE, value.strip());
	}

	/** A build's own Client ID, if it is a GitHub App's: otherwise the player sets one up like everyone. */
	private static String builtInClientId() {
		String builtIn = FabricLoader.getInstance().getModContainer(CraftSync.MOD_ID)
			.map(mod -> mod.getMetadata().getCustomValue("craftsync:client_id"))
			.map(value -> value.getAsString())
			.orElse("");
		return looksLikeClientId(builtIn) ? builtIn.strip() : "";
	}

	private static String clientId() {
		String builtIn = builtInClientId();
		if (!builtIn.isBlank()) {
			return builtIn;
		}
		String pasted = pastedClientId();
		return looksLikeClientId(pasted) ? pasted : "";
	}

	private static String pastedClientId() {
		try {
			return Files.exists(CLIENT_ID_FILE) ? Files.readString(CLIENT_ID_FILE).strip() : "";
		} catch (IOException e) {
			return "";
		}
	}

	public static DeviceCode startLogin() throws IOException {
		HttpResponse<String> response = send(formRequest("https://github.com/login/device/code", "client_id=" + enc(clientId())), HttpResponse.BodyHandlers.ofString());
		JsonObject o = parseObject(response.body());
		String error = o != null && o.has("error") ? o.get("error").getAsString() : null;
		// GitHub answers 404 to an unknown id. Only then, or without device flow, drop a pasted id so the setup guide shows
		// up again: a busy or rate-limited GitHub says nothing about the id.
		if (response.statusCode() == 404 || "device_flow_disabled".equals(error) || "incorrect_client_credentials".equals(error)) {
			if (builtInClientId().isBlank()) {
				Files.deleteIfExists(CLIENT_ID_FILE);
			}
			throw new SyncException(new Message("craftsync.login.bad_client_id"), SyncException.Next.FIX_IN_MENU);
		}
		if (response.statusCode() >= 300 || o == null || error != null) {
			throw new IOException("Device code request failed: " + response.statusCode() + " " + error);
		}
		return new DeviceCode(o.get("device_code").getAsString(), o.get("user_code").getAsString(), o.get("verification_uri").getAsString(), o.get("interval").getAsInt());
	}

	public static boolean finishLogin(DeviceCode code, BooleanSupplier cancelled) throws IOException {
		int interval = code.interval();
		JsonObject grant = null;
		while (grant == null) {
			sleep(interval);
			if (cancelled.getAsBoolean()) {
				return false;
			}
			JsonObject o = form("https://github.com/login/oauth/access_token",
				"client_id=" + enc(clientId()) + "&device_code=" + enc(code.deviceCode()) + "&grant_type=urn:ietf:params:oauth:grant-type:device_code");
			if (o.has("access_token")) {
				grant = o;
			} else if (!o.has("error")) {
				throw new IOException("Unexpected device login reply");
			} else {
				switch (o.get("error").getAsString()) {
					case "authorization_pending" -> {}
					case "slow_down" -> interval = o.has("interval") ? o.get("interval").getAsInt() : interval + 5;
					case "expired_token" -> throw new SyncException(new Message("craftsync.login.expired"), SyncException.Next.RETRY);
					case "access_denied" -> throw new SyncException(new Message("craftsync.login.denied"), SyncException.Next.RETRY);
					default -> throw new IOException("Device login failed: " + o.get("error").getAsString());
				}
			}
		}

		String token = grant.get("access_token").getAsString();
		JsonObject user = api(token, "GET", "/user", null);
		String login = user.get("login").getAsString();
		ensureRepo(token, login);
		Saved saved = granted(grant, login, user.get("id").getAsLong());
		save(saved);
		current = saved;
		return true;
	}

	/**
	 * Run once at startup, off the game thread: picks up a renamed account and the id of a login saved before 0.2.5. Logs out
	 * when the login can't be used safely (see {@link #unsafe}): a public repository would show anyone the worlds and the
	 * names of the player's computers. Returns why, then, for the player.
	 */
	public static @Nullable Message refresh() {
		if (dropped) {
			dropped = false;
			return new Message("craftsync.login.app_required");
		}
		Saved saved = current;
		if (saved == null) {
			return null;
		}
		try {
			saved = saved();
			JsonObject user = api(saved.token(), "GET", "/user", null);
			Saved now = new Saved(saved.token(), user.get("login").getAsString(), user.get("id").getAsLong(), saved.refresh(), saved.expires());
			Message unsafe = unsafe(now.token(), now.login());
			if (unsafe != null) {
				logout();
				return unsafe;
			}
			if (!now.equals(saved) && current == saved) {
				save(now);
				current = now;
			}
		} catch (IOException | RuntimeException e) {
			LOG.info("GitHub account not refreshed, tried again at next start: {}", e.toString());
		}
		return null;
	}

	public static void logout() throws IOException {
		Files.deleteIfExists(FILE);
		current = null;
	}

	private static byte @Nullable [] readFile(String ref, String path) throws IOException {
		Saved saved = saved();
		HttpRequest request = request(saved.token(), "/repos/" + saved.login() + "/" + REPO_NAME + "/contents/" + path + "?ref=" + enc(ref))
			.header("Accept", "application/vnd.github.raw")
			.GET()
			.build();
		HttpResponse<byte[]> response = send(request, HttpResponse.BodyHandlers.ofByteArray());
		if (response.statusCode() == 404) {
			return null;
		}
		check(response.statusCode(), path, saved.token());
		return response.body();
	}

	/**
	 * Keeps only the last {@code keep} commits of a world once it has more than {@code max}: each one is a full restore point,
	 * older ones just eat space. Returns true if the branch was rewritten.
	 */
	private static boolean pruneHistory(String branch, int keep, int max) throws IOException {
		Saved saved = saved();
		String token = saved.token();
		String repo = "/repos/" + saved.login() + "/" + REPO_NAME;
		JsonArray commits = call(token, "GET", repo + "/commits?per_page=" + (max + 1) + "&sha=" + enc(branch), null).getAsJsonArray();
		if (commits.size() <= max) {
			return false;
		}
		String parent = null;
		for (int i = keep - 1; i >= 0; i--) {
			JsonObject old = commits.get(i).getAsJsonObject().getAsJsonObject("commit");
			JsonObject body = new JsonObject();
			body.addProperty("message", old.get("message").getAsString());
			body.addProperty("tree", old.getAsJsonObject("tree").get("sha").getAsString());
			// Their dates too: the list of versions shows them.
			body.add("author", old.get("author"));
			body.add("committer", old.get("committer"));
			JsonArray parents = new JsonArray();
			if (parent != null) {
				parents.add(parent);
			}
			body.add("parents", parents);
			parent = call(token, "POST", repo + "/git/commits", body).getAsJsonObject().get("sha").getAsString();
		}
		if (!moveBranch(token, repo, branch, commits.get(0).getAsJsonObject().get("sha").getAsString(), parent)) {
			// Most often another computer pushed meanwhile: the branch stays as it is, nothing is lost.
			LOG.info("History cleanup of {} skipped", branch);
			return false;
		}
		return true;
	}

	private static List<Storage.Commit> history(String branch, int max) throws IOException {
		Saved saved = saved();
		String repo = "/repos/" + saved.login() + "/" + REPO_NAME;
		List<Storage.Commit> history = new ArrayList<>();
		for (JsonElement element : call(saved.token(), "GET", repo + "/commits?per_page=" + max + "&sha=" + enc(branch), null).getAsJsonArray()) {
			JsonObject commit = element.getAsJsonObject();
			JsonObject details = commit.getAsJsonObject("commit");
			long time = Instant.parse(details.getAsJsonObject("committer").get("date").getAsString()).toEpochMilli();
			history.add(new Storage.Commit(commit.get("sha").getAsString(), time, details.get("message").getAsString()));
		}
		return history;
	}

	/** Made by GitHub from the old version's tree, which it already has: nothing of the world is downloaded or sent. */
	private static @Nullable String restore(String branch, String version, String head, byte[] info, String message) throws IOException {
		Saved saved = saved();
		String token = saved.token();
		String repo = "/repos/" + saved.login() + "/" + REPO_NAME;
		JsonObject entry = new JsonObject();
		entry.addProperty("path", "craftsync.json");
		entry.addProperty("mode", "100644");
		entry.addProperty("type", "blob");
		entry.addProperty("content", new String(info, StandardCharsets.UTF_8));
		JsonArray entries = new JsonArray();
		entries.add(entry);
		JsonObject tree = new JsonObject();
		tree.addProperty("base_tree", api(token, "GET", repo + "/git/commits/" + version, null).getAsJsonObject("tree").get("sha").getAsString());
		tree.add("tree", entries);
		JsonObject commit = new JsonObject();
		commit.addProperty("message", message);
		commit.addProperty("tree", api(token, "POST", repo + "/git/trees", tree).get("sha").getAsString());
		JsonArray parents = new JsonArray();
		parents.add(head);
		commit.add("parents", parents);
		String restored = api(token, "POST", repo + "/git/commits", commit).get("sha").getAsString();
		return moveBranch(token, repo, branch, head, restored) ? restored : null;
	}

	/** False when the branch no longer points at {@code before}: another computer pushed meanwhile. */
	private static boolean moveBranch(String token, String repo, String branch, String before, String after) throws IOException {
		JsonObject variables = new JsonObject();
		variables.addProperty("repo", api(token, "GET", repo, null).get("node_id").getAsString());
		variables.addProperty("ref", "refs/heads/" + branch);
		variables.addProperty("before", before);
		variables.addProperty("after", after);
		JsonObject query = new JsonObject();
		query.addProperty("query", MOVE_REF);
		query.add("variables", variables);
		JsonObject reply = api(token, "POST", "/graphql", query);
		if (reply.has("errors")) {
			LOG.info("Branch {} not moved: {}", branch, reply.get("errors"));
			return false;
		}
		return true;
	}

	private static void ensureRepo(String token, String login) throws IOException {
		Message unsafe = unsafe(token, login);
		if (unsafe != null) {
			throw new SyncException(unsafe, SyncException.Next.RETRY);
		}
		addReadmeIfEmpty(token, "/repos/" + login + "/" + REPO_NAME);
	}

	/**
	 * Why this login can't be used, or null: the app can't see the worlds repository, the repository is public, or the app
	 * reaches more than its files.
	 */
	private static @Nullable Message unsafe(String token, String login) throws IOException {
		HttpResponse<String> repo = send(request(token, "/repos/" + login + "/" + REPO_NAME).GET().build(), HttpResponse.BodyHandlers.ofString());
		if (repo.statusCode() == 404) {
			// The app only sees the repositories it is installed on, and can't create one: the setup guide has the player do it.
			return new Message("craftsync.login.no_repo", REPO_NAME);
		}
		check(repo.statusCode(), REPO_NAME, token);
		JsonObject existing = parseObject(repo.body());
		if (existing == null || !existing.has("private") || !existing.get("private").getAsBoolean()) {
			return new Message("craftsync.login.repo_public", REPO_NAME);
		}
		return tooBroad(token, login);
	}

	/** The app's token reaches every repository it is installed on, with all its permissions: only the files of the worlds repository are accepted. */
	private static @Nullable Message tooBroad(String token, String login) throws IOException {
		for (JsonElement element : api(token, "GET", "/user/installations", null).getAsJsonArray("installations")) {
			JsonObject installation = element.getAsJsonObject();
			String owner = installation.getAsJsonObject("account").get("login").getAsString();
			if (!owner.equalsIgnoreCase(login)) {
				// Installed on an organization too: its repositories are reachable, whatever the selection there.
				return new Message("craftsync.login.other_install", owner);
			}
			for (String permission : installation.getAsJsonObject("permissions").keySet()) {
				if (!permission.equals("contents") && !permission.equals("metadata")) {
					return new Message("craftsync.login.extra_permissions", REPO_NAME);
				}
			}
			if ("all".equals(installation.get("repository_selection").getAsString())) {
				return new Message("craftsync.login.all_repos", REPO_NAME);
			}
			// Two are enough: besides the worlds repository, a single other one is refused.
			JsonObject repos = api(token, "GET", "/user/installations/" + installation.get("id").getAsLong() + "/repositories?per_page=2", null);
			for (JsonElement repo : repos.getAsJsonArray("repositories")) {
				if (!repo.getAsJsonObject().get("full_name").getAsString().equalsIgnoreCase(login + "/" + REPO_NAME)) {
					return new Message("craftsync.login.all_repos", REPO_NAME);
				}
			}
		}
		return null;
	}

	/** In an empty repository the first world becomes the default branch, which GitHub then refuses to delete. */
	private static void addReadmeIfEmpty(String token, String repo) {
		try {
			if (call(token, "GET", repo + "/branches?per_page=1", null).getAsJsonArray().isEmpty()) {
				JsonObject readme = new JsonObject();
				readme.addProperty("message", "Initial commit");
				readme.addProperty("content", Base64.getEncoder().encodeToString(
					("# " + REPO_NAME + "\nMinecraft worlds synced by CraftSync\n").getBytes(StandardCharsets.UTF_8)));
				call(token, "PUT", repo + "/contents/README.md", readme);
			}
		} catch (IOException | RuntimeException e) {
			LOG.warn("Could not add a README to the empty {} repository", REPO_NAME, e);
		}
	}

	private static JsonObject api(String token, String method, String path, @Nullable JsonObject body) throws IOException {
		return call(token, method, path, body).getAsJsonObject();
	}

	private static JsonElement call(String token, String method, String path, @Nullable JsonObject body) throws IOException {
		HttpRequest request = request(token, path)
			.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.toString()))
			.build();
		HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());
		check(response.statusCode(), path, token);
		return JsonParser.parseString(response.body());
	}

	private static HttpRequest.Builder request(String token, String path) {
		return HttpRequest.newBuilder(URI.create("https://api.github.com" + path))
			.timeout(Duration.ofMinutes(2))
			.header("Authorization", "Bearer " + token)
			.header("Accept", "application/vnd.github+json")
			.header("X-GitHub-Api-Version", "2022-11-28")
			.header("User-Agent", "CraftSync");
	}

	private static JsonObject form(String url, String body) throws IOException {
		HttpResponse<String> response = send(formRequest(url, body), HttpResponse.BodyHandlers.ofString());
		check(response.statusCode(), url, null);
		return JsonParser.parseString(response.body()).getAsJsonObject();
	}

	private static HttpRequest formRequest(String url, String body) {
		return HttpRequest.newBuilder(URI.create(url))
			.timeout(Duration.ofSeconds(30))
			.header("Accept", "application/json")
			.header("Content-Type", "application/x-www-form-urlencoded")
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.build();
	}

	private static <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException {
		try {
			return HTTP.send(request, handler);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new InterruptedIOException();
		}
	}

	/** {@code token} is the one the request was sent with, null for the login endpoints, which use none. */
	private static void check(int status, String what, @Nullable String token) throws IOException {
		if (status == 401 && token != null) {
			throw expired(token);
		}
		if (status >= 300) {
			// Without the account name: the error ends up in the game log, which players post when asking for help.
			throw new IOException("GitHub answered " + status + " for " + what.replaceFirst("^/repos/[^/]+/", "/repos/<account>/"));
		}
	}

	/**
	 * Forgets a token GitHub no longer accepts, so the menu offers to log in again. Not on a refusal GitHub doesn't confirm,
	 * nor when another game on this computer renewed the login meanwhile: then the request only has to be made again.
	 */
	private static IOException expired(@Nullable String token) {
		Saved saved = current;
		// A late reply to a request sent with an older token must not log out a login made since.
		if (saved != null && (token == null || saved.token().equals(token))) {
			Saved disk = read();
			if (disk != null && !disk.token().equals(saved.token())) {
				current = disk;
				return new IOException("The login was renewed by another game meanwhile");
			}
			if (token != null && !refusedAgain(token)) {
				return new IOException("GitHub refused the login once, but not when asked again");
			}
			current = null;
			try {
				Files.deleteIfExists(FILE);
			} catch (IOException e) {
				LOG.warn("Could not delete {}", FILE, e);
			}
		}
		return new SyncException(new Message("craftsync.error.session"), SyncException.Next.FIX_IN_MENU);
	}

	/** Asks GitHub once more who the token belongs to: only a second refusal is taken as the login being gone. */
	private static boolean refusedAgain(String token) {
		try {
			return send(request(token, "/user").GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode() == 401;
		} catch (IOException e) {
			// No answer says nothing about the login.
			return false;
		}
	}

	private static void sleep(int seconds) throws InterruptedIOException {
		try {
			Thread.sleep(seconds * 1000L);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new InterruptedIOException();
		}
	}

	private static String enc(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

	private static @Nullable JsonObject parseObject(String body) {
		try {
			JsonElement json = JsonParser.parseString(body);
			return json.isJsonObject() ? json.getAsJsonObject() : null;
		} catch (RuntimeException e) {
			return null;
		}
	}

	/** A Flatpak launcher can only write under XDG_DATA_HOME, which it sets. Empty or relative, the spec says to ignore it: it would point into the game folder. */
	public static Path dataDir() {
		String xdg = System.getenv("XDG_DATA_HOME");
		try {
			if (xdg != null && !xdg.isEmpty() && Path.of(xdg).isAbsolute()) {
				return Path.of(xdg, "craftsync");
			}
		} catch (InvalidPathException e) {
			LOG.warn("Ignoring XDG_DATA_HOME {}", xdg);
		}
		return Path.of(System.getProperty("user.home"), ".craftsync");
	}

	private static void save(Saved saved) throws IOException {
		Files.createDirectories(FILE.getParent());
		// Written aside then renamed: a crash halfway never leaves the player logged out.
		Path tmp = FILE.resolveSibling(FILE.getFileName() + ".tmp");
		Files.deleteIfExists(tmp);
		if (FILE.getFileSystem().supportedFileAttributeViews().contains("posix")) {
			// Created readable by this account only before the token goes in.
			Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
		}
		Files.writeString(tmp, GSON.toJson(saved));
		Files.move(tmp, FILE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
	}

	private static @Nullable Saved load() {
		try {
			// Up to 0.2.1 the token lived in config/: move it out, and remove copies left in other game folders.
			if (Files.exists(OLD_FILE)) {
				if (!Files.exists(FILE)) {
					save(GSON.fromJson(Files.readString(OLD_FILE), Saved.class));
				}
				Files.delete(OLD_FILE);
			}
		} catch (IOException | RuntimeException e) {
			LOG.warn("Ignoring unreadable {}", OLD_FILE, e);
		}
		Saved saved = read();
		if (saved != null && saved.token().startsWith("gho_")) {
			// Made before 0.3.5 with an OAuth app (GitHub's gho_ tokens), which reaches every repository of the account. Told
			// by the token, not by this game folder's Client ID: the login is shared by every game folder of the computer.
			LOG.info("Removing a login made with an OAuth app: CraftSync only uses a GitHub App now");
			dropped = true;
			try {
				Files.deleteIfExists(FILE);
			} catch (IOException e) {
				LOG.warn("Could not delete {}", FILE, e);
			}
			return null;
		}
		return saved;
	}

	private static @Nullable Saved read() {
		try {
			Saved saved = Files.exists(FILE) ? GSON.fromJson(Files.readString(FILE), Saved.class) : null;
			if (saved != null && (saved.token() == null || saved.token().isBlank() || saved.login() == null || saved.login().isBlank())) {
				// Damaged: better logged out, with the menu offering to log in, than logged in with nothing that works.
				LOG.warn("Ignoring incomplete {}", FILE);
				return null;
			}
			return saved;
		} catch (IOException | RuntimeException e) {
			LOG.warn("Ignoring unreadable {}", FILE, e);
			return null;
		}
	}
}
