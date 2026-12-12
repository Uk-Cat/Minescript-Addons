package com.minescript.addons.download;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minescript.addons.data.RepoEntry;
import com.minescript.addons.data.RepoEntry.ScriptFile;
import com.minescript.addons.manager.AtomicFileWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class GitHubAPI {
    private static final Logger LOGGER = LoggerFactory.getLogger("minescript-addons");
    private static final String API_BASE = "https://api.github.com";
    private static final String RAW_BASE = "https://raw.githubusercontent.com";
    private static final String USER_AGENT = "MinescriptAddons/1.0";
    private static final List<String> SCRIPT_EXTENSIONS = List.of(".py", ".pyj");

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(3);
    private static final Set<String> INFO_IN_FLIGHT = ConcurrentHashMap.newKeySet();

    /**
     * Fetch author/description for a repo once (deduplicated while in flight, cached on the
     * shared RepoEntry afterwards). Lets the manager UI show the author without first
     * expanding the repo to list its files. Failures are swallowed (retry next open).
     */
    public static CompletableFuture<RepoEntry> ensureRepoInfo(RepoEntry repo) {
        if (repo.isInfoFetched()) {
            return CompletableFuture.completedFuture(repo);
        }
        String url = repo.getUrl();
        if (url != null && !INFO_IN_FLIGHT.add(url)) {
            return CompletableFuture.completedFuture(repo);
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                fetchRepoInfo(repo.getOwner(), repo.getRepo(), repo);
            } catch (Exception e) {
                LOGGER.debug("Repo info fetch failed for {}: {}", repo.getName(), e.getMessage());
            } finally {
                if (url != null) INFO_IN_FLIGHT.remove(url);
            }
            return repo;
        }, EXECUTOR);
    }

    public static CompletableFuture<List<ScriptFile>> listScriptFiles(RepoEntry repo) {
        return CompletableFuture.supplyAsync(() -> {
            String owner = repo.getOwner();
            String repoName = repo.getRepo();
            if (owner == null || repoName == null) {
                throw new IllegalArgumentException("Invalid GitHub URL: " + repo.getUrl());
            }
            try {
                if (!repo.isInfoFetched()) {
                    fetchRepoInfo(owner, repoName, repo);
                }
            } catch (Exception e) {
                throw new RuntimeException("Failed to fetch repo info: " + e.getMessage(), e);
            }
            // Fast path: one Git Trees API request per repo (vs one Contents request per directory).
            // Falls back to per-directory Contents listing when the tree is truncated
            // (very large repos) or the Trees endpoint is unavailable.
            List<ScriptFile> viaTrees = listViaTrees(owner, repoName, repo.getApiRef(), repo.getApiPath());
            if (viaTrees != null) {
                LOGGER.info("Found {} script files in {} (trees API)", viaTrees.size(), repo.getName());
                return viaTrees;
            }
            LOGGER.info("Falling back to Contents API listing for {}", repo.getName());
            return listViaContents(repo);
        }, EXECUTOR);
    }

    /**
     * @return script files from a single recursive Trees API call, or {@code null} to fall back
     *         to the Contents API (non-200 response, truncated tree, or any failure).
     *         Blob SHAs from the Trees API are identical to Contents API SHAs, so update
     *         comparisons against previously stored SHAs remain valid.
     */
    private static List<ScriptFile> listViaTrees(String owner, String repoName, String ref, String path) {
        try {
            String apiUrl = API_BASE + "/repos/" + owner + "/" + repoName
                + "/git/trees/" + encodePath(ref) + "?recursive=1";
            HttpURLConnection conn = (HttpURLConnection) URI.create(apiUrl).toURL().openConnection();
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Accept", "application/vnd.github.v3+json");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            if (conn.getResponseCode() != 200) {
                LOGGER.debug("Trees API returned {} for {}/{}", conn.getResponseCode(), owner, repoName);
                return null;
            }
            JsonObject json = JsonParser.parseString(readStream(conn.getInputStream())).getAsJsonObject();
            if (json.has("truncated") && json.get("truncated").getAsBoolean()) {
                return null;
            }
            String prefix = path == null ? "" : path;
            List<ScriptFile> result = new ArrayList<>();
            for (JsonElement el : json.getAsJsonArray("tree")) {
                JsonObject obj = el.getAsJsonObject();
                if (!"blob".equals(obj.get("type").getAsString())) continue;
                String entryPath = obj.get("path").getAsString();
                if (!prefix.isEmpty() && !entryPath.equals(prefix) && !entryPath.startsWith(prefix + "/")) continue;
                String name = entryPath.substring(entryPath.lastIndexOf('/') + 1);
                if (!isScriptFile(name)) continue;
                String downloadUrl = RAW_BASE + "/" + owner + "/" + repoName + "/"
                    + encodePath(ref) + "/" + encodePath(entryPath);
                long size = obj.has("size") && !obj.get("size").isJsonNull() ? obj.get("size").getAsLong() : 0;
                result.add(new ScriptFile(name, downloadUrl, size, getStringOrEmpty(obj, "sha")));
            }
            return result;
        } catch (Exception e) {
            LOGGER.debug("Trees API listing failed for {}/{}: {}", owner, repoName, e.getMessage());
            return null;
        }
    }

    private static List<ScriptFile> listViaContents(RepoEntry repo) {
            String owner = repo.getOwner();
            String repoName = repo.getRepo();
            String ref = repo.getApiRef();
            String path = repo.getApiPath();

            if (owner == null || repoName == null) {
                throw new IllegalArgumentException("Invalid GitHub URL: " + repo.getUrl());
            }

            List<ScriptFile> result = new ArrayList<>();

            try {
                String apiUrl = API_BASE + "/repos/" + owner + "/" + repoName
                    + "/contents/" + encodePath(path)
                    + "?ref=" + URLEncoder.encode(ref, StandardCharsets.UTF_8);

                LOGGER.info("Fetching file list from: {}", apiUrl);

                HttpURLConnection conn = (HttpURLConnection) URI.create(apiUrl).toURL().openConnection();
                conn.setRequestProperty("User-Agent", USER_AGENT);
                conn.setRequestProperty("Accept", "application/vnd.github.v3+json");
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(10000);

                int responseCode = conn.getResponseCode();
                if (responseCode != 200) {
                    String errorBody = readStream(conn.getErrorStream());
                    throw new IOException("GitHub API returned " + responseCode + ": " + errorBody);
                }

                String body = readStream(conn.getInputStream());
                JsonElement json = JsonParser.parseString(body);

                if (json.isJsonArray()) {
                    JsonArray arr = json.getAsJsonArray();
                    for (JsonElement el : arr) {
                        JsonObject obj = el.getAsJsonObject();
                        String itemName = obj.get("name").getAsString();
                        String type = obj.get("type").getAsString();

                        if (type.equals("file") && isScriptFile(itemName)) {
                            String downloadUrl = obj.get("download_url").getAsString();
                            long size = obj.get("size").getAsLong();
                            result.add(new ScriptFile(itemName, downloadUrl, size, getStringOrEmpty(obj, "sha")));
                        } else if (type.equals("dir")) {
                            String dirPath = obj.get("path").getAsString();
                            result.addAll(listFilesRecursive(owner, repoName, ref, dirPath));
                        }
                    }
                } else if (json.isJsonObject()) {
                    JsonObject obj = json.getAsJsonObject();
                    String itemName = obj.get("name").getAsString();
                    String type = obj.get("type").getAsString();
                    if (type.equals("file") && isScriptFile(itemName)) {
                        String downloadUrl = obj.get("download_url").getAsString();
                        long size = obj.get("size").getAsLong();
                        result.add(new ScriptFile(itemName, downloadUrl, size, getStringOrEmpty(obj, "sha")));
                    }
                }

                LOGGER.info("Found {} script files in {}", result.size(), repo.getName());
            } catch (Exception e) {
                LOGGER.error("Failed to list files for {}: {}", repo.getName(), e.getMessage());
                throw new RuntimeException("Failed to fetch file list: " + e.getMessage(), e);
            }

            return result;
    }

    public static CompletableFuture<RepoEntry> fetchAndPopulateRepo(RepoEntry repo) {
        return CompletableFuture.supplyAsync(() -> {
            String owner = repo.getOwner();
            String repoName = repo.getRepo();
            if (owner == null || repoName == null) {
                throw new IllegalArgumentException("Invalid GitHub URL: " + repo.getUrl());
            }
            try {
                fetchRepoInfo(owner, repoName, repo);
                validateRefPath(owner, repoName, repo.getApiRef(), repo.getApiPath());
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return repo;
        }, EXECUTOR);
    }

    static void fetchRepoInfo(String owner, String repoName, RepoEntry repo) throws IOException {
        String infoUrl = API_BASE + "/repos/" + owner + "/" + repoName;
        HttpURLConnection conn = (HttpURLConnection) URI.create(infoUrl).toURL().openConnection();
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Accept", "application/vnd.github.v3+json");
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);

        int responseCode = conn.getResponseCode();
        if (responseCode == 404) {
            throw new IOException("Repository not found (404)");
        }
        if (responseCode != 200) {
            String errorBody = readStream(conn.getErrorStream());
            throw new IOException("GitHub API returned " + responseCode + ": " + errorBody);
        }

        String body = readStream(conn.getInputStream());
        JsonObject json = JsonParser.parseString(body).getAsJsonObject();
        if (json.has("description") && !json.get("description").isJsonNull()) {
            repo.setDescription(json.get("description").getAsString());
        }
        if (json.has("owner") && json.getAsJsonObject("owner").has("login")) {
            repo.setAuthor(json.getAsJsonObject("owner").get("login").getAsString());
        }
        // Mark fetched even when description/author were absent, so desc-less repos
        // aren't refetched on every file listing.
        repo.setInfoFetched(true);
        LOGGER.info("Fetched repo info for {}: desc='{}' author='{}'",
            repo.getName(), repo.getDescription(), repo.getAuthor());
    }

    static void validateRefPath(String owner, String repoName, String ref, String path) throws IOException {
        String apiUrl = API_BASE + "/repos/" + owner + "/" + repoName
            + "/contents/" + encodePath(path)
            + "?ref=" + URLEncoder.encode(ref, StandardCharsets.UTF_8);
        HttpURLConnection conn = (HttpURLConnection) URI.create(apiUrl).toURL().openConnection();
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Accept", "application/vnd.github.v3+json");
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);

        int responseCode = conn.getResponseCode();
        if (responseCode == 404) {
            throw new IOException("Branch or path not found. Check that '" + ref + "' exists and the path is correct (404)");
        }
        if (responseCode != 200) {
            String errorBody = readStream(conn.getErrorStream());
            throw new IOException("GitHub API returned " + responseCode + ": " + errorBody);
        }
    }

    private static List<ScriptFile> listFilesRecursive(String owner, String repo, String ref, String path) {
        List<ScriptFile> result = new ArrayList<>();
        try {
            String apiUrl = API_BASE + "/repos/" + owner + "/" + repo
                + "/contents/" + encodePath(path)
                + "?ref=" + URLEncoder.encode(ref, StandardCharsets.UTF_8);

            HttpURLConnection conn = (HttpURLConnection) URI.create(apiUrl).toURL().openConnection();
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Accept", "application/vnd.github.v3+json");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);

            if (conn.getResponseCode() != 200) return result;

            String body = readStream(conn.getInputStream());
            JsonElement json = JsonParser.parseString(body);

            if (json.isJsonArray()) {
                JsonArray arr = json.getAsJsonArray();
                for (JsonElement el : arr) {
                    JsonObject obj = el.getAsJsonObject();
                    String itemName = obj.get("name").getAsString();
                    String type = obj.get("type").getAsString();
                    if (type.equals("file") && isScriptFile(itemName)) {
                        String downloadUrl = obj.get("download_url").getAsString();
                        long size = obj.get("size").getAsLong();
                        result.add(new ScriptFile(itemName, downloadUrl, size, getStringOrEmpty(obj, "sha")));
                    } else if (type.equals("dir")) {
                        String dirPath = obj.get("path").getAsString();
                        result.addAll(listFilesRecursive(owner, repo, ref, dirPath));
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Error listing subdirectory {}: {}", path, e.getMessage());
        }
        return result;
    }

    public static CompletableFuture<DownloadResult> downloadFile(String fileName, String downloadUrl, Path targetFolder) {
        return downloadFile(fileName, downloadUrl, targetFolder, false);
    }

    /**
     * @param overwrite if true, overwrite the existing file in place (used for updates).
     *                  if false, keep old behaviour of writing file_1, file_2, ... on collision (fresh installs).
     */
    public static CompletableFuture<DownloadResult> downloadFile(String fileName, String downloadUrl, Path targetFolder, boolean overwrite) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                LOGGER.info("Downloading {} from {}", fileName, downloadUrl);

                HttpURLConnection conn = (HttpURLConnection) URI.create(downloadUrl).toURL().openConnection();
                conn.setRequestProperty("User-Agent", USER_AGENT);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(30000);

                int responseCode = conn.getResponseCode();
                if (responseCode != 200) {
                    return new DownloadResult(fileName, false, "HTTP " + responseCode);
                }

                Path targetFile = targetFolder.resolve(fileName);
                if (!overwrite) {
                    int counter = 1;
                    while (Files.exists(targetFile)) {
                        String baseName = fileName.contains(".") ? fileName.substring(0, fileName.lastIndexOf('.')) : fileName;
                        String ext = fileName.contains(".") ? fileName.substring(fileName.lastIndexOf('.')) : "";
                        targetFile = targetFolder.resolve(baseName + "_" + counter + ext);
                        counter++;
                    }
                }

                Files.createDirectories(targetFolder);

                // Stream to a temp file in the same folder, then move it into place.
                // A failed/interrupted download never truncates an existing script.
                Path tmp = AtomicFileWriter.createTempIn(targetFolder);
                try {
                    try (InputStream in = conn.getInputStream();
                         OutputStream out = Files.newOutputStream(tmp)) {
                        byte[] buffer = new byte[8192];
                        int len;
                        while ((len = in.read(buffer)) != -1) {
                            out.write(buffer, 0, len);
                        }
                    }
                    if (!overwrite) {
                        // Re-resolve a free name at move time in case it appeared meanwhile.
                        int counter = 1;
                        while (Files.exists(targetFile)) {
                            String baseName = fileName.contains(".") ? fileName.substring(0, fileName.lastIndexOf('.')) : fileName;
                            String ext = fileName.contains(".") ? fileName.substring(fileName.lastIndexOf('.')) : "";
                            targetFile = targetFolder.resolve(baseName + "_" + counter + ext);
                            counter++;
                        }
                    }
                    AtomicFileWriter.moveIntoPlace(tmp, targetFile, overwrite);
                } finally {
                    Files.deleteIfExists(tmp);
                }

                LOGGER.info("Successfully downloaded {} to {}", fileName, targetFile);
                return new DownloadResult(targetFile.getFileName().toString(), true, null);
            } catch (Exception e) {
                LOGGER.error("Failed to download {}: {}", fileName, e.getMessage());
                return new DownloadResult(fileName, false, e.getMessage());
            }
        }, EXECUTOR);
    }

    private static boolean isScriptFile(String name) {
        String lower = name.toLowerCase();
        for (String ext : SCRIPT_EXTENSIONS) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    private static String getStringOrEmpty(JsonObject obj, String key) {
        try {
            if (obj.has(key) && !obj.get(key).isJsonNull()) {
                return obj.get(key).getAsString();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static String encodePath(String path) {
        if (path == null || path.isEmpty()) return "";
        StringBuilder result = new StringBuilder();
        for (char c : path.toCharArray()) {
            if (c == '/') result.append('/');
            // URLEncoder is for form data: it emits '+' for space, which is wrong in a URL path.
            else result.append(URLEncoder.encode(String.valueOf(c), StandardCharsets.UTF_8).replace("+", "%20"));
        }
        return result.toString();
    }

    private static String readStream(InputStream stream) throws IOException {
        if (stream == null) return "";
        BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    public static CompletableFuture<List<RepoEntry>> fetchCuratedRepos() {
        return CompletableFuture.supplyAsync(() -> {
            List<RepoEntry> repos = new ArrayList<>();
            try {
                String curatedUrl = RAW_BASE + "/Uk-Cat/Minescript-Addons/main/URLS.json";
                LOGGER.info("Fetching curated repos from: {}", curatedUrl);

                HttpURLConnection conn = (HttpURLConnection) URI.create(curatedUrl).toURL().openConnection();
                conn.setRequestProperty("User-Agent", USER_AGENT);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(10000);

                if (conn.getResponseCode() != 200) {
                    LOGGER.warn("Failed to fetch URLS.json: HTTP {}", conn.getResponseCode());
                    return repos;
                }

                String body = readStream(conn.getInputStream());
                JsonObject json = JsonParser.parseString(body).getAsJsonObject();
                JsonArray arr = json.getAsJsonArray("repos");

                for (JsonElement el : arr) {
                    String url = el.getAsString();
                    RepoEntry repo = RepoEntry.fromUrl(url, null);
                    repos.add(repo);
                }

                LOGGER.info("Fetched {} curated repos from URLS.json", repos.size());
            } catch (Exception e) {
                LOGGER.warn("Failed to fetch URLS.json: {}", e.getMessage());
            }
            return repos;
        }, EXECUTOR);
    }

    public record DownloadResult(String fileName, boolean success, String errorMessage) {}
}
