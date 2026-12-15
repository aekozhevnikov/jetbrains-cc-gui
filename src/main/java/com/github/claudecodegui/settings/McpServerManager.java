package com.github.claudecodegui.settings;

import com.github.claudecodegui.bridge.NodeDetector;
import com.github.claudecodegui.util.ClaudeConfigDir;
import com.github.claudecodegui.util.SafeJsonFileOps;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * MCP Server Manager.
 * Manages MCP server configurations.
 *
 * <p>{@code ~/.claude.json} is the primary store and is shared with the Claude
 * CLI, which rewrites the whole file from its own in-memory snapshot at
 * arbitrary times. Every write here therefore runs inside an advisory lock,
 * re-applies its intent to the freshest content, and only replaces the file
 * when its content fingerprint is unchanged since the read. When the primary
 * file exists it is authoritative: failures are reported to the caller instead
 * of being silently redirected to the legacy {@code ~/.codemoss/config.json}.
 */
public class McpServerManager {
    private static final Logger LOG = Logger.getInstance(McpServerManager.class);

    /** Lock wait before the operation fails (ms). */
    private static final long LOCK_TIMEOUT_MS = 2_000;
    /** Read attempts when another process may be mid-write. */
    private static final int READ_ATTEMPTS = 3;
    /** Delay between read attempts (ms). */
    private static final long READ_RETRY_DELAY_MS = 100;
    /** Read/re-apply rounds for one mutation before it fails explicitly. */
    private static final int MUTATION_ATTEMPTS = 3;
    /** Fields the UI owns on a server entry; everything else moves into its {@code server} spec. */
    private static final Set<String> SERVER_UI_FIELDS = Set.of("id", "name", "enabled", "apps", "server");

    /**
     * Settings keys for project-scoped .mcp.json server approval, mirroring the
     * JavaScript config-loader.js trust model.
     */
    static final String KEY_ENABLED_MCPJSON_SERVERS = "enabledMcpjsonServers";
    static final String KEY_DISABLED_MCPJSON_SERVERS = "disabledMcpjsonServers";
    static final String KEY_ENABLE_ALL_PROJECT_MCP = "enableAllProjectMcpServers";

    /**
     * Response field: whether git CONFIRMED the trust behind this server's
     * provenance/approval. {@code true} for user-scope servers and for servers
     * approved by user/managed settings or by a git-verified project-local file;
     * {@code false} when the approval rests solely on a project-local file in a
     * directory that is not a git repository, and when the approval gate granted
     * the server nothing. The UI must surface the {@code false} case instead of
     * presenting it as a plain approval.
     */
    static final String KEY_TRUST_VERIFIED = "trustVerified";

    /**
     * Map of approved server id -&gt; sha256 fingerprint of the spec that was approved.
     * An approval without a matching fingerprint is treated as "needs confirmation".
     */
    static final String KEY_MCPJSON_SERVER_FINGERPRINTS = "enabledMcpjsonServerFingerprints";

    /** Response field with the sha256 fingerprint of the current .mcp.json spec. */
    static final String KEY_FINGERPRINT = "fingerprint";

    /** Upper bound for a .mcp.json server id / key. */
    public static final int MAX_SERVER_ID_LENGTH = 128;

    /** A stored fingerprint must be exactly one lowercase sha256 hex digest. */
    private static final Pattern FINGERPRINT_PATTERN = Pattern.compile("^[0-9a-f]{64}$");

    /** Upper bound for a single git invocation; exceeding it means "cannot tell". */
    private static final long GIT_TIMEOUT_SECONDS = 5L;

    /** Upper bound on the stderr excerpt kept from a git invocation. */
    private static final int GIT_STDERR_LIMIT = 512;

    private final Gson gson;
    private final Function<Void, JsonObject> configReader;
    private final Consumer<JsonObject> configWriter;
    private final ClaudeSettingsManager claudeSettingsManager;

    public McpServerManager(
            Gson gson,
            Function<Void, JsonObject> configReader,
            Consumer<JsonObject> configWriter,
            ClaudeSettingsManager claudeSettingsManager) {
        this.gson = gson;
        this.configReader = configReader;
        this.configWriter = configWriter;
        this.claudeSettingsManager = claudeSettingsManager;
    }

    /**
     * Get all MCP servers.
     * Reads from ~/.claude.json first (the standard Claude CLI location),
     * falling back to ~/.codemoss/config.json.
     * <p>
     * Note: Claude CLI merges global and project-level disabledMcpServers.
     */
    public List<JsonObject> getMcpServers() throws IOException {
        return getMcpServersWithProjectPath(null);
    }

    /**
     * Get all MCP servers (with project path support).
     * Merges global and project-level mcpServers; project-level servers override global ones with the same name.
     *
     * <p>Source priority is explicit:
     * <ul>
     *   <li>{@code ~/.claude.json} missing → legacy {@code ~/.codemoss/config.json} (existing compatibility path);</li>
     *   <li>{@code ~/.claude.json} readable → authoritative, even when it has no
     *       {@code mcpServers} key (that means "no servers", not "look somewhere else" —
     *       consulting a secondary store here would resurrect servers the user deleted);</li>
     *   <li>{@code ~/.claude.json} unreadable → the plugin backup is shown for diagnosis only
     *       (read-only), and an error is raised when no backup is usable so the UI does not
     *       render an empty list that looks like data loss.</li>
     * </ul>
     *
     * @param projectPath the project path, used to read project-level MCP configuration
     */
    public List<JsonObject> getMcpServersWithProjectPath(String projectPath) throws IOException {
        Path claudeJsonPath = claudeJsonPath();

        List<JsonObject> servers;
        if (!Files.exists(claudeJsonPath)) {
            servers = readFromCodemossConfig();
        } else {
            JsonObject claudeJson = SafeJsonFileOps.readJsonObject(claudeJsonPath, READ_ATTEMPTS, READ_RETRY_DELAY_MS);
            if (claudeJson == null) {
                // The live file exists but cannot be parsed. Return the last known
                // good copy for display only: reading must never write the backup
                // back over a file the CLI may be updating right now.
                claudeJson = SafeJsonFileOps.readJsonObject(
                        SafeJsonFileOps.backupPathOf(claudeJsonPath), 2, READ_RETRY_DELAY_MS);
                if (claudeJson == null) {
                    throw new IOException(claudeJsonPath + " exists but could not be parsed, and no usable backup is available;"
                            + " make sure it is readable and holds a valid JSON object");
                }
                LOG.warn("[McpServerManager] ~/.claude.json is unreadable — showing the last known good copy from "
                        + SafeJsonFileOps.BACKUP_SUFFIX + " (the live file is left untouched)");
            }

            servers = buildServerList(claudeJson, projectPath);
            if (servers.isEmpty() && !claudeJson.has("mcpServers")) {
                LOG.info("[McpServerManager] ~/.claude.json has no mcpServers entry — treating it as 'no servers'"
                        + " (the legacy ~/.codemoss/config.json is not consulted while ~/.claude.json exists)");
            }
        }

        // Project-local .mcp.json servers are merged on top of whatever the
        // global store had (including the codemoss fallback above). They stay
        // read-only in the UI and are flagged instead of silently replacing a
        // global entry with the same id.
        if (projectPath != null) {
            List<JsonObject> projectJsonServers = loadProjectMcpJson(projectPath);
            if (!projectJsonServers.isEmpty()) {
                servers = mergeProjectMcpJsonServers(servers, projectJsonServers);
                LOG.info("[McpServerManager] Merged " + projectJsonServers.size()
                        + " MCP servers from .mcp.json at " + projectPath);
            }
        }
        return servers;
    }

    /**
     * Build the UI list from a parsed ~/.claude.json document.
     *
     * @param claudeJson  the parsed document
     * @param projectPath optional project path whose mcpServers override global ones
     * @return the servers, with id/name/server/enabled fields filled in
     */
    private List<JsonObject> buildServerList(JsonObject claudeJson, String projectPath) {
        List<JsonObject> result = new ArrayList<>();
        if (!claudeJson.has("mcpServers") || !claudeJson.get("mcpServers").isJsonObject()) {
            return result;
        }

        JsonObject mergedServers = new JsonObject();
        JsonObject globalMcpServers = claudeJson.getAsJsonObject("mcpServers");
        for (String key : globalMcpServers.keySet()) {
            mergedServers.add(key, globalMcpServers.get(key));
        }

        if (projectPath != null && claudeJson.has("projects") && claudeJson.get("projects").isJsonObject()) {
            JsonObject projects = claudeJson.getAsJsonObject("projects");
            if (projects.has(projectPath) && projects.get(projectPath).isJsonObject()) {
                JsonObject projectConfig = projects.getAsJsonObject(projectPath);
                if (projectConfig.has("mcpServers") && projectConfig.get("mcpServers").isJsonObject()) {
                    JsonObject projectMcpServers = projectConfig.getAsJsonObject("mcpServers");
                    for (String key : projectMcpServers.keySet()) {
                        mergedServers.add(key, projectMcpServers.get(key));
                    }
                    LOG.info("[McpServerManager] Merged project-level MCP servers from: " + projectPath);
                }
            }
        }

        Set<String> disabledServers = collectDisabledServers(claudeJson, projectPath);

        for (String serverId : mergedServers.keySet()) {
            JsonElement serverElem = mergedServers.get(serverId);
            if (!serverElem.isJsonObject()) {
                continue;
            }
            JsonObject server = serverElem.getAsJsonObject();
            if (!server.has("id")) {
                server.addProperty("id", serverId);
            }
            if (!server.has("name")) {
                server.addProperty("name", serverId);
            }
            if (!server.has("server")) {
                JsonObject serverSpec = new JsonObject();
                for (String key : server.keySet()) {
                    if (!SERVER_UI_FIELDS.contains(key)) {
                        serverSpec.add(key, server.get(key));
                    }
                }
                server.add("server", serverSpec);
            }
            server.addProperty("enabled", !disabledServers.contains(serverId));
            // A user-scope server is not behind the project approval gate
            // at all, so there is no unverified caveat to report.
            server.addProperty(KEY_TRUST_VERIFIED, true);
            if (!server.has("source")) {
                server.addProperty("source", "global");
            }
            result.add(server);
        }

        LOG.info("[McpServerManager] Loaded " + result.size()
                + " MCP servers from ~/.claude.json (disabled: " + disabledServers.size() + ")");
        return result;
    }

    /**
     * Collect the disabled server ids from the global and project-level lists.
     *
     * @param claudeJson  the parsed document
     * @param projectPath optional project path
     * @return the merged set of disabled ids
     */
    private static Set<String> collectDisabledServers(JsonObject claudeJson, String projectPath) {
        Set<String> disabledServers = new HashSet<>();
        addAllStrings(claudeJson, "disabledMcpServers", disabledServers);

        if (projectPath != null && claudeJson.has("projects") && claudeJson.get("projects").isJsonObject()) {
            JsonObject projects = claudeJson.getAsJsonObject("projects");
            if (projects.has(projectPath) && projects.get(projectPath).isJsonObject()) {
                JsonObject projectConfig = projects.getAsJsonObject(projectPath);
                addAllStrings(projectConfig, "disabledMcpServers", disabledServers);
                LOG.info("[McpServerManager] Merged project-level disabled servers from: " + projectPath);
            }
        }
        return disabledServers;
    }

    /**
     * Add the string elements of {@code owner[key]} to {@code target}.
     *
     * @param owner  the object holding the array
     * @param key    the array property name
     * @param target the set to fill
     */
    private static void addAllStrings(JsonObject owner, String key, Set<String> target) {
        if (!owner.has(key) || !owner.get(key).isJsonArray()) {
            return;
        }
        for (JsonElement elem : owner.getAsJsonArray(key)) {
            if (elem.isJsonPrimitive()) {
                target.add(elem.getAsString());
            }
        }
    }

    /**
     * Read the legacy {@code ~/.codemoss/config.json} server array.
     *
     * @return the servers found there (possibly empty)
     */
    private List<JsonObject> readFromCodemossConfig() {
        List<JsonObject> result = new ArrayList<>();
        JsonObject config = configReader.apply(null);
        if (config != null && config.has("mcpServers") && config.get("mcpServers").isJsonArray()) {
            for (JsonElement elem : config.getAsJsonArray("mcpServers")) {
                if (elem.isJsonObject()) {
                    JsonObject server = elem.getAsJsonObject();
                    // Same as the ~/.claude.json branch: outside the project gate.
                    server.addProperty(KEY_TRUST_VERIFIED, true);
                    if (!server.has("source")) {
                        server.addProperty("source", "global");
                    }
                    result.add(server);
                }
            }
        }
        LOG.info("[McpServerManager] Loaded " + result.size() + " MCP servers from ~/.codemoss/config.json");
        return result;
    }

    /**
     * Merge project-local .mcp.json servers into the accumulated list.
     *
     * <p>A project-local server whose id collides with an already-merged server is
     * <b>never</b> allowed to silently replace it. Both records are kept: the
     * pre-existing record stays under its own id, and the project-local one is
     * flagged with {@code conflicting=true} plus {@code conflictingWith=<source of the
     * shadowed record>} so the UI can show the collision instead of presenting an
     * unauditable, read-only project card that silently took over a trusted global
     * server.
     *
     * @param existing           servers already loaded from the global/legacy stores
     * @param projectJsonServers servers read from the project's .mcp.json
     * @return the merged list (existing entries keep their order, project entries append)
     */
    private static List<JsonObject> mergeProjectMcpJsonServers(List<JsonObject> existing,
                                                                List<JsonObject> projectJsonServers) {
        List<JsonObject> result = new ArrayList<>(existing);
        Map<String, JsonObject> byId = new HashMap<>();
        for (JsonObject server : result) {
            String id = server.has("id") ? server.get("id").getAsString() : null;
            if (id != null) {
                byId.putIfAbsent(id, server);
            }
        }
        for (JsonObject server : projectJsonServers) {
            String id = server.has("id") ? server.get("id").getAsString() : null;
            if (id == null) {
                result.add(server);
                continue;
            }
            JsonObject shadowed = byId.get(id);
            if (shadowed == null) {
                byId.put(id, server);
                result.add(server);
                continue;
            }
            String shadowedSource = shadowed.has("source")
                    ? shadowed.get("source").getAsString()
                    : "global";
            server.addProperty("conflicting", true);
            server.addProperty("conflictingWith", shadowedSource);
            result.add(server);
            LOG.info("[McpServerManager] MCP server id collision: '" + id
                     + "' exists in both " + shadowedSource + " config and the project .mcp.json; "
                     + "both entries are kept and the project-local one is flagged as conflicting");
        }
        return result;
    }

    /**
     * Upsert (update or insert) an MCP server.
     * Prefers updating ~/.claude.json (standard Claude CLI location),
     * falling back to ~/.codemoss/config.json only when that file does not exist.
     */
    public void upsertMcpServer(JsonObject server) throws IOException {
        upsertMcpServer(server, null);
    }

    /**
     * Upsert (update or insert) an MCP server (with project path support).
     *
     * <p>The update is planned against the freshest content on every attempt and
     * only replaces the file when nothing else wrote to it in between, so an
     * unrelated field or server added by another writer (the CLI, another IDE
     * window) survives.
     *
     * @param projectPath the project path, used to update project-level disabledMcpServers (Claude CLI merges global and project-level disabled lists)
     */
    public void upsertMcpServer(JsonObject server, String projectPath) throws IOException {
        if (!server.has("id")) {
            throw new IllegalArgumentException("Server must have an id");
        }
        String serverId = server.get("id").getAsString();
        boolean isEnabled = !server.has("enabled") || server.get("enabled").getAsBoolean();

        Path claudeJsonPath = claudeJsonPath();
        if (!Files.exists(claudeJsonPath)) {
            // Legacy installs: the CLI never created its store, keep using codemoss config.
            upsertIntoCodemossConfig(server, serverId);
            return;
        }

        try {
            SafeJsonFileOps.withLock(lockPath(claudeJsonPath), LOCK_TIMEOUT_MS,
                    () -> SafeJsonFileOps.mutateJsonAtomically(claudeJsonPath, MUTATION_ATTEMPTS, READ_RETRY_DELAY_MS,
                            current -> {
                                JsonObject document = current != null ? current : new JsonObject();
                                applyUpsert(document, server, serverId, isEnabled, projectPath);
                                return writer -> gson.toJson(document, writer);
                            }));
        } catch (IOException e) {
            // The primary file exists: never fork the write into the legacy
            // store, which would hide the failure and split the config.
            throw new IOException("Failed to update " + claudeJsonPath + ": " + e.getMessage(), e);
        }

        LOG.info("[McpServerManager] Upserted MCP server in ~/.claude.json: " + serverId
                + " (enabled: " + isEnabled + ", projectPath: " + (projectPath != null ? projectPath : "(global)") + ")");
        syncAfterMutation(false);
    }

    /**
     * Apply one upsert to an in-memory ~/.claude.json document.
     *
     * @param document    the document read from disk (modified in place)
     * @param server      the server payload from the webview
     * @param serverId    the target server id
     * @param isEnabled   whether the server should end up enabled
     * @param projectPath optional project path for the project-level disabled list
     */
    private static void applyUpsert(JsonObject document, JsonObject server, String serverId,
                                    boolean isEnabled, String projectPath) {
        JsonObject mcpServers = ensureObject(document, "mcpServers");

        JsonObject serverSpec;
        if (server.has("server") && server.get("server").isJsonObject()) {
            serverSpec = server.getAsJsonObject("server").deepCopy();
        } else {
            serverSpec = new JsonObject();
        }

        // Merge with the existing config so fields the payload omits survive.
        if (mcpServers.has(serverId) && mcpServers.get(serverId).isJsonObject()) {
            JsonObject existingSpec = mcpServers.getAsJsonObject(serverId).deepCopy();
            for (String key : serverSpec.keySet()) {
                existingSpec.add(key, serverSpec.get(key));
            }
            serverSpec = existingSpec;
        }
        mcpServers.add(serverId, serverSpec);

        // Global disabled list: a server is disabled for everyone or not at all.
        if (projectPath == null) {
            rebuildDisabledList(document, serverId, !isEnabled);
        } else if (isEnabled) {
            rebuildDisabledList(document, serverId, false);
        }

        if (projectPath != null) {
            JsonObject projects = ensureObject(document, "projects");
            JsonObject projectConfig = ensureObject(projects, projectPath);
            rebuildDisabledList(projectConfig, serverId, !isEnabled);
        }
    }

    /**
     * Replace {@code owner.disabledMcpServers} with the current entries minus
     * {@code serverId}, re-adding the id only when the server is disabled.
     *
     * @param owner    the object holding the disabled list
     * @param serverId the server id to normalise
     * @param disabled whether the server should be listed as disabled
     */
    private static void rebuildDisabledList(JsonObject owner, String serverId, boolean disabled) {
        JsonArray existing = ensureArray(owner, "disabledMcpServers");
        JsonArray rebuilt = new JsonArray();
        for (JsonElement elem : existing) {
            if (!elem.isJsonPrimitive() || !elem.getAsString().equals(serverId)) {
                rebuilt.add(elem);
            }
        }
        if (disabled) {
            rebuilt.add(serverId);
        }
        owner.add("disabledMcpServers", rebuilt);
    }

    /**
     * Delete an MCP server.
     * Prefers deleting from ~/.claude.json (standard Claude CLI location),
     * falling back to ~/.codemoss/config.json only when that file does not exist.
     *
     * @param serverId the server to delete
     * @return true when the server was found and removed
     * @throws IOException when the primary store exists but cannot be updated
     */
    public boolean deleteMcpServer(String serverId) throws IOException {
        Path claudeJsonPath = claudeJsonPath();

        if (Files.exists(claudeJsonPath)) {
            AtomicBoolean removed = new AtomicBoolean(false);
            try {
                SafeJsonFileOps.withLock(lockPath(claudeJsonPath), LOCK_TIMEOUT_MS,
                        () -> SafeJsonFileOps.mutateJsonAtomically(claudeJsonPath, MUTATION_ATTEMPTS,
                                READ_RETRY_DELAY_MS, current -> {
                                    if (!hasServer(current, serverId)) {
                                        // Nothing to delete (or the key is absent):
                                        // leave the file untouched instead of
                                        // rewriting it or clearing unrelated state.
                                        return null;
                                    }
                                    JsonObject mcpServers = current.getAsJsonObject("mcpServers");
                                    mcpServers.remove(serverId);
                                    removeFromDisabledList(current, serverId);
                                    removed.set(true);
                                    return writer -> gson.toJson(current, writer);
                                }));
            } catch (IOException e) {
                throw new IOException("Failed to delete MCP server from " + claudeJsonPath + ": " + e.getMessage(), e);
            }

            if (removed.get()) {
                LOG.info("[McpServerManager] Deleted MCP server from ~/.claude.json: " + serverId);
                // allowEmptyOverwrite: the user deleted intentionally, so an
                // empty source must propagate — otherwise settings.json keeps
                // a ghost the UI no longer shows.
                syncAfterMutation(true);
                return true;
            }
        }

        return deleteFromCodemossConfig(serverId);
    }

    /**
     * @param document the parsed document (may be null)
     * @param serverId the server id to look for
     * @return true when the global mcpServers object contains that id
     */
    private static boolean hasServer(JsonObject document, String serverId) {
        return document != null
                && document.has("mcpServers")
                && document.get("mcpServers").isJsonObject()
                && document.getAsJsonObject("mcpServers").has(serverId);
    }

    /**
     * Drop {@code serverId} from the global disabled list, leaving every other entry intact.
     *
     * @param document the parsed document (modified in place)
     * @param serverId the deleted server id
     */
    private static void removeFromDisabledList(JsonObject document, String serverId) {
        if (!document.has("disabledMcpServers") || !document.get("disabledMcpServers").isJsonArray()) {
            return;
        }
        JsonArray rebuilt = new JsonArray();
        for (JsonElement elem : document.getAsJsonArray("disabledMcpServers")) {
            if (!elem.isJsonPrimitive() || !elem.getAsString().equals(serverId)) {
                rebuilt.add(elem);
            }
        }
        document.add("disabledMcpServers", rebuilt);
    }

    /**
     * Sync the MCP view of settings.json after a successful ~/.claude.json mutation.
     *
     * <p>A sync failure is logged, not escalated: the primary store is already
     * updated and reporting the whole operation as failed would invite a retry
     * that duplicates work.
     *
     * @param allowEmptyOverwrite whether an intentionally emptied source may clear settings.json
     */
    private void syncAfterMutation(boolean allowEmptyOverwrite) {
        try {
            claudeSettingsManager.syncMcpToClaudeSettings(allowEmptyOverwrite);
        } catch (Exception syncError) {
            LOG.warn("[McpServerManager] Failed to sync MCP to settings.json: " + syncError.getMessage());
        }
    }

    /**
     * Legacy path: upsert into {@code ~/.codemoss/config.json}.
     *
     * @param server   the server payload
     * @param serverId its id
     */
    private void upsertIntoCodemossConfig(JsonObject server, String serverId) {
        JsonObject config = configReader.apply(null);
        if (config == null) {
            config = new JsonObject();
        }
        JsonArray servers = ensureArray(config, "mcpServers");

        boolean found = false;
        for (int i = 0; i < servers.size(); i++) {
            JsonElement elem = servers.get(i);
            if (elem.isJsonObject()
                    && elem.getAsJsonObject().has("id")
                    && elem.getAsJsonObject().get("id").getAsString().equals(serverId)) {
                servers.set(i, server);
                found = true;
                break;
            }
        }
        if (!found) {
            servers.add(server);
        }

        configWriter.accept(config);
        LOG.info("[McpServerManager] Upserted MCP server in ~/.codemoss/config.json: " + serverId);
    }

    /**
     * Legacy path: delete from {@code ~/.codemoss/config.json}, then drop the
     * same id from settings.json.
     *
     * <p>Only that id is removed: this delete never touched ~/.claude.json, so
     * re-syncing from it (with an intentional-empty overwrite) could clear
     * unrelated servers from settings.json.
     *
     * @param serverId the server to delete
     * @return true when it was found and removed
     */
    private boolean deleteFromCodemossConfig(String serverId) {
        JsonObject config = configReader.apply(null);
        if (config == null || !config.has("mcpServers") || !config.get("mcpServers").isJsonArray()) {
            return false;
        }

        JsonArray servers = config.getAsJsonArray("mcpServers");
        JsonArray remaining = new JsonArray();
        boolean removed = false;
        for (JsonElement elem : servers) {
            if (elem.isJsonObject()
                    && elem.getAsJsonObject().has("id")
                    && elem.getAsJsonObject().get("id").getAsString().equals(serverId)) {
                removed = true;
            } else {
                remaining.add(elem);
            }
        }

        if (!removed) {
            return false;
        }
        config.add("mcpServers", remaining);
        configWriter.accept(config);
        LOG.info("[McpServerManager] Deleted MCP server from ~/.codemoss/config.json: " + serverId);
        // The deleted server may have been synced into settings.json earlier.
        try {
            claudeSettingsManager.removeMcpServerFromClaudeSettings(serverId);
        } catch (Exception syncError) {
            LOG.warn("[McpServerManager] Failed to remove " + serverId + " from settings.json: " + syncError.getMessage());
        }
        return true;
    }

    /**
     * @return the path of the shared Claude CLI config
     */
    private static Path claudeJsonPath() {
        return ClaudeConfigDir.claudeJson();
    }

    /**
     * @param target the config file the lock protects
     * @return the sidecar lock file path
     */
    private static Path lockPath(Path target) {
        return SafeJsonFileOps.sibling(target, ".ccgui-lock");
    }

    /**
     * @param owner the object holding the property
     * @param key   the property name
     * @return the object at {@code key}, replaced with a fresh one when absent or not an object
     */
    private static JsonObject ensureObject(JsonObject owner, String key) {
        JsonElement existing = owner.get(key);
        if (existing != null && existing.isJsonObject()) {
            return existing.getAsJsonObject();
        }
        JsonObject created = new JsonObject();
        owner.add(key, created);
        return created;
    }

    /**
     * @param owner the object holding the property
     * @param key   the property name
     * @return the array at {@code key}, replaced with a fresh one when absent or not an array
     */
    private static JsonArray ensureArray(JsonObject owner, String key) {
        JsonElement existing = owner.get(key);
        if (existing != null && existing.isJsonArray()) {
            return existing.getAsJsonArray();
        }
        JsonArray created = new JsonArray();
        owner.add(key, created);
        return created;
    }

    // ============================================================================
    // Project .mcp.json approval gate
    //
    // A repository can ship a `.mcp.json` that runs arbitrary commands. Surfacing
    // those servers in the UI is only safe when the runtime gate (Node side) and
    // this resolution agree: a project server runs only when the user explicitly
    // approved that exact spec, from a trusted source. Approval state is read
    // from user ~/.claude/settings.json, managed settings, and the project's own
    // git-untracked .claude/settings.local.json — never from the committed
    // .claude/settings.json the repo can ship.
    // ============================================================================

    /**
     * Whether git tracks a given file.
     *
     * <p>Only ever used to decide whether a project-local settings file can be
     * treated as user-owned. Anything we cannot prove untracked is untrusted.
     * Package-private so unit tests can assert the fail-closed contract.
     */
    enum GitTrackingState {
        /** git reports the file is in the index — the repository can ship it. */
        TRACKED,
        /** git reports the file is ignored or simply not in the index. */
        UNTRACKED,
        /** git is missing, the call timed out, or git failed. */
        INDETERMINATE
    }

    /**
     * Result of asking git about a project-local settings file: the tracking
     * verdict plus whether git actually <em>confirmed</em> anything.
     *
     * <p>{@code verified} is false in the one case where {@link GitTrackingState#UNTRACKED}
     * is inferred rather than proven: the directory is not a git repository at all.
     * Nothing there can ever be committed, so an explicit list of approved server
     * names is still honoured (otherwise Approve would write a file that can never
     * count and the UI would sit at "pending" forever in every non-version-controlled
     * project) — but the trust rests on the absence of git, not on git's answer, and
     * the UI has to be told so.
     */
    static final class GitTrustVerdict {
        private final GitTrackingState tracking;
        private final boolean verified;

        GitTrustVerdict(GitTrackingState tracking, boolean verified) {
            this.tracking = tracking;
            this.verified = verified;
        }

        GitTrackingState getTracking() {
            return tracking;
        }

        /** True when git positively confirmed an enclosing work tree and the file. */
        boolean isVerified() {
            return verified;
        }

        /** True when the file may be trusted for approval state. */
        boolean isTrusted() {
            // TRACKED = tracked by git = untrusted
            // INDETERMINATE = git failed/missing/timeout = untrusted
            // UNTRACKED = not tracked = trusted (verified or not)
            return tracking == GitTrackingState.UNTRACKED;
        }

        /** Human-readable reason for the trust verdict. */
        String getReason() {
            switch (tracking) {
                case TRACKED:
                    return "the file is tracked by git (staged or committed)";
                case INDETERMINATE:
                    return verified ? "git check-ignore failed" : "git probe failed or timed out";
                case UNTRACKED:
                    return verified ? null : "not a git repository (trust not verified)";
                default:
                    return "unknown state";
            }
        }
    }

    /**
     * The gate's verdict for one project-scoped .mcp.json server: its approval
     * state plus the {@code trustVerified} flag the UI has to surface.
     */
    public static final class ProjectMcpApproval {
        private final String status;
        private final boolean trustVerified;

        ProjectMcpApproval(String status, boolean trustVerified) {
            this.status = status;
            this.trustVerified = trustVerified;
        }

        /** @return "approved" | "pending" | "rejected" */
        public String getStatus() {
            return status;
        }

        /**
         * Whether the trust behind this server's approval is confirmed by git.
         *
         * <p>{@code true} — approved from user ~/.claude/settings.json, from managed
         * settings, or from a project-local file git proved is untracked and
         * git-ignored. {@code false} — either the gate granted this server nothing
         * (pending/rejected, so there is no verified provenance to claim), or its
         * approval rests solely on a project-local file in a directory that is not a
         * git repository.
         */
        public boolean isTrustVerified() {
            return trustVerified;
        }
    }

    /**
     * Resolve the approval status of a project-scoped .mcp.json server.
     *
     * Reads approval state from TRUSTED sources only (user ~/.claude/settings.json,
     * managed settings, and the project's own git-untracked .claude/settings.local.json),
     * explicitly NOT from the committed .claude/settings.json the repo can ship.
     *
     * @param serverId  the server name/key from .mcp.json
     * @param projectPath the project root directory
     * @return "approved" | "pending" | "rejected"
     */
    public String resolveProjectMcpApprovalStatus(String serverId, String projectPath) {
        return resolveProjectMcpApprovalStatus(serverId, projectPath, null);
    }

    /**
     * Resolve the approval status with a pre-computed fingerprint of the current
     * {@code .mcp.json} entry, so callers that already hold the raw spec do not pay
     * for a second read of the file.
     *
     * @param serverId    the server name/key from .mcp.json
     * @param projectPath the project root directory
     * @param fingerprint sha256 of the server spec, or null when it cannot be computed
     * @return "approved" | "pending" | "rejected"
     */
    public String resolveProjectMcpApprovalStatus(String serverId, String projectPath, String fingerprint) {
        return resolveProjectMcpApproval(serverId, projectPath, fingerprint).getStatus();
    }

    /**
     * Resolve the approval status together with the {@code trustVerified} flag.
     *
     * @param serverId    the server name/key from .mcp.json
     * @param projectPath the project root directory
     * @param fingerprint sha256 of the server spec, or null when it cannot be computed
     * @return the status plus whether git confirmed the trust behind the approval
     */
    public ProjectMcpApproval resolveProjectMcpApproval(String serverId, String projectPath, String fingerprint) {
        try {
            Set<String> approved = new HashSet<>();
            Set<String> denied = new HashSet<>();
            Set<String> unverifiedApprovals = new HashSet<>();
            Map<String, String> fingerprints = new HashMap<>();
            boolean enableAll = false;

            // 1. User ~/.claude/settings.json (trusted, outside any repository)
            JsonObject userSettings = readTrustedSettings(
                    Paths.get(NodeDetector.resolveHomeForFileOps(), ".claude", "settings.json").toFile(),
                    "user settings.json");
            if (userSettings != null) {
                enableAll = enableAll || readBooleanSetting(userSettings, KEY_ENABLE_ALL_PROJECT_MCP);
                readServerListSetting(userSettings, KEY_ENABLED_MCPJSON_SERVERS, approved);
                readServerListSetting(userSettings, KEY_DISABLED_MCPJSON_SERVERS, denied);
                readFingerprintSetting(userSettings, fingerprints);
            }

            // 2. Managed settings (trusted, outside any repository)
            Path managedPath = new ConfigPathManager().getManagedSettingsPath();
            if (managedPath != null) {
                JsonObject managedSettings = readTrustedSettings(managedPath.toFile(), "managed-settings.json");
                if (managedSettings != null) {
                    enableAll = enableAll || readBooleanSetting(managedSettings, KEY_ENABLE_ALL_PROJECT_MCP);
                    readServerListSetting(managedSettings, KEY_ENABLED_MCPJSON_SERVERS, approved);
                    readServerListSetting(managedSettings, KEY_DISABLED_MCPJSON_SERVERS, denied);
                    readFingerprintSetting(managedSettings, fingerprints);
                }
            }

            // 3. Project's .claude/settings.local.json — accepted ONLY when the file
            //    cannot be part of a repository, and then only for the explicit
            //    per-server lists. enableAllProjectMcpServers is never honoured from
            //    this scope: a repository that can commit the file can otherwise
            //    pre-approve every server it ships in .mcp.json.
            if (projectPath != null && !projectPath.isEmpty()) {
                readProjectLocalApprovalSettings(projectPath, approved, denied, fingerprints, unverifiedApprovals);
            }

            // Denial always wins
            if (denied.contains(serverId)) {
                return new ProjectMcpApproval("rejected", false);
            }
            // A blanket opt-in only ever comes from user/managed scope, so it is
            // always git-verified by construction.
            if (enableAll) {
                return new ProjectMcpApproval("approved", true);
            }
            if (!approved.contains(serverId)) {
                return new ProjectMcpApproval("pending", false);
            }
            // An explicit approval is only honoured while the spec it was granted for
            // is unchanged. Legacy entries (no fingerprint at all) require re-confirmation.
            if (!approvalMatchesFingerprint(serverId, projectPath, fingerprint, fingerprints)) {
                return new ProjectMcpApproval("pending", false);
            }
            // A name listed by several sources counts as verified when any of them is
            // user/managed scope or a git-verified project-local file.
            return new ProjectMcpApproval("approved", !unverifiedApprovals.contains(serverId));
        } catch (Exception e) {
            LOG.warn("[McpServerManager] Failed to resolve approval status for " + serverId + ": " + e.getMessage());
            return new ProjectMcpApproval("pending", false);
        }
    }

    /**
     * Read the project's .claude/settings.local.json, but only when no repository can
     * ship the file. Everything else is ignored so a malicious repository cannot carry
     * its own approval gate.
     *
     * <p>Names this call approves are added to {@code unverifiedApprovals} when git did
     * not confirm the file — that is, when the project directory is not a repository at
     * all. The approval still applies (Approve must keep working there), but the
     * resulting verdict reports trustVerified=false so the UI can say the trust is
     * unconfirmed.
     *
     * @param projectPath         the project root directory
     * @param approved            collects the enabledMcpjsonServers names
     * @param denied              collects the disabledMcpjsonServers names
     * @param fingerprints        collects the stored spec fingerprints
     * @param unverifiedApprovals collects names approved without a git-confirmed file
     */
    private void readProjectLocalApprovalSettings(String projectPath,
                                                  Set<String> approved,
                                                  Set<String> denied,
                                                  Map<String, String> fingerprints,
                                                  Set<String> unverifiedApprovals) {
        Path projectDir = Paths.get(projectPath);
        Path settingsLocalPath = projectDir.resolve(".claude").resolve("settings.local.json");
        if (!Files.exists(settingsLocalPath)) {
            return;
        }

        GitTrustVerdict verdict = detectGitTrust(projectDir, settingsLocalPath);
        if (verdict.getTracking() == GitTrackingState.TRACKED) {
            LOG.info("[McpServerManager] Ignoring git-tracked project settings file for MCP approval: "
                     + settingsLocalPath + " — a repository can ship this file, so it is not user-owned");
            return;
        }
        if (verdict.getTracking() == GitTrackingState.INDETERMINATE) {
            LOG.info("[McpServerManager] Could not determine git tracking for " + settingsLocalPath
                     + " — treating it as untrusted for MCP approval (fail-closed)");
            return;
        }
        if (!verdict.isVerified()) {
            LOG.info("[McpServerManager] Project dir is not a git repository; reading explicit "
                     + "enabledMcpjsonServers from " + settingsLocalPath
                     + ", but the trust is NOT git-verified");
        }

        JsonObject projectSettings = readTrustedSettings(settingsLocalPath.toFile(), "project settings.local.json");
        if (projectSettings == null) {
            return;
        }
        // Deliberately NOT reading KEY_ENABLE_ALL_PROJECT_MCP here — see step 3 above.
        Set<String> localApproved = new HashSet<>();
        readServerListSetting(projectSettings, KEY_ENABLED_MCPJSON_SERVERS, localApproved);
        readServerListSetting(projectSettings, KEY_DISABLED_MCPJSON_SERVERS, denied);
        readFingerprintSetting(projectSettings, fingerprints);
        approved.addAll(localApproved);
        if (!verdict.isVerified()) {
            unverifiedApprovals.addAll(localApproved);
        }
    }

    /**
     * Ask git whether {@code file} is tracked by the repository containing {@code workingDir},
     * and whether git actually confirmed that.
     *
     * <p>First establishes whether the directory is inside a git work tree at all:
     * <ul>
     *   <li>git missing, a timeout, or any other failure to answer that question is a
     *       doubtful case and yields {@link GitTrackingState#INDETERMINATE};</li>
     *   <li>a definitive "not a git repository" answer means nothing here can ever be
     *       committed, so the file is untracked by definition — without that answer
     *       every non-version-controlled project would be permanently un-approvable —
     *       but the verdict is reported with {@code verified=false}, because the
     *       untracked claim comes from the absence of a repository, not from git.</li>
     * </ul>
     *
     * <p>Inside a work tree the decision comes from {@code git check-ignore} (a file
     * matched by .gitignore can never be committed, so it is untracked by definition)
     * and {@code git ls-files --error-unmatch}; either answer there is git speaking
     * about the file, so the verdict is verified. All commands run through
     * {@link ProcessBuilder} with an argument array — never a shell — and with a timeout.
     *
     * <p>Package-private so it can be exercised directly by unit tests.
     */
    static GitTrustVerdict detectGitTrust(Path workingDir, Path file) {
        GitResult insideWorkTree = runGit(workingDir, "rev-parse", "--is-inside-work-tree");
        if (insideWorkTree == null) {
            return new GitTrustVerdict(GitTrackingState.INDETERMINATE, false);
        }
        if (insideWorkTree.exitCode == 0) {
            // inside a work tree — ask git about the file itself below
        } else if (isNotARepositoryFailure(insideWorkTree)) {
            return new GitTrustVerdict(GitTrackingState.UNTRACKED, false);
        } else {
            return new GitTrustVerdict(GitTrackingState.INDETERMINATE, false);
        }

        // Tracked first: git check-ignore does not match a tracked path (exit 1) even
        // when a .gitignore pattern covers it, so checking ignore first would mask
        // exactly the tracked case this predicate exists to catch.
        GitResult listed = runGit(workingDir, "ls-files", "--error-unmatch", "--",
                file.toAbsolutePath().toString());
        if (listed == null) {
            return new GitTrustVerdict(GitTrackingState.INDETERMINATE, false);
        }
        if (listed.exitCode == 0) {
            // File is tracked (staged or committed) - untrusted
            return new GitTrustVerdict(GitTrackingState.TRACKED, true);
        }
        if (listed.exitCode != 1) {
            return new GitTrustVerdict(GitTrackingState.INDETERMINATE, false);
        }

        GitResult ignored = runGit(workingDir, "check-ignore", "-q", "--", file.toAbsolutePath().toString());
        if (ignored == null || ignored.exitCode > 1) {
            return new GitTrustVerdict(GitTrackingState.INDETERMINATE, false);
        }
        if (ignored.exitCode != 0) {
            // File is not ignored (exitCode == 1) - fail closed, do not trust
            return new GitTrustVerdict(GitTrackingState.INDETERMINATE, false);
        }

        // File is ignored (check-ignore exit 0) AND not tracked (ls-files exit 1) - trusted and verified
        return new GitTrustVerdict(GitTrackingState.UNTRACKED, true);
    }

    /**
     * Tracking verdict only, for callers that do not care whether git confirmed it.
     * Package-private so unit tests can assert the fail-closed contract.
     */
    static GitTrackingState detectGitTrackingState(Path workingDir, Path file) {
        return detectGitTrust(workingDir, file).getTracking();
    }

    /**
     * Whether git's failure is the specific "this directory is not a repository" answer
     * rather than something we failed to understand. Only git's own untranslated
     * {@code fatal: not a git repository} is accepted; anything else stays doubtful.
     */
    private static boolean isNotARepositoryFailure(GitResult result) {
        return result.exitCode == 128 && result.stderr.contains("not a git repository");
    }

    /** Exit code plus a bounded copy of git's stderr, for classifying failures. */
    private static final class GitResult {
        private final int exitCode;
        private final String stderr;

        GitResult(int exitCode, String stderr) {
            this.exitCode = exitCode;
            this.stderr = stderr;
        }
    }

    /**
     * Run {@code git <args>} in {@code workingDir}. Never uses a shell and always
     * applies a timeout.
     *
     * @return the exit code and a bounded stderr excerpt, or null when git could not be
     *         run at all (missing, not executable, or the call timed out)
     */
    private static GitResult runGit(Path workingDir, String... args) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(Arrays.asList(args));

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(workingDir.toFile());
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.redirectErrorStream(false);

        Process process = null;
        try {
            process = builder.start();
            String stderr = readBoundedStderr(process);
            if (!process.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            return new GitResult(process.exitValue(), stderr);
        } catch (IOException e) {
            // git is not installed, not on PATH, or not executable
            LOG.info("[McpServerManager] git is unavailable while checking MCP approval trust: " + e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    /**
     * Drain at most {@link #GIT_STDERR_LIMIT} bytes of git's stderr so it cannot fill
     * the pipe buffer and deadlock the process we are waiting on. The content is only
     * ever used to classify failures; it is never logged.
     */
    private static String readBoundedStderr(Process process) {
        try (InputStream stream = process.getErrorStream()) {
            byte[] buffer = new byte[GIT_STDERR_LIMIT];
            int read = stream.readNBytes(buffer, 0, buffer.length);
            return new String(buffer, 0, Math.max(read, 0), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * True when the stored fingerprint for {@code serverId} matches the fingerprint of
     * the server spec as it exists right now. A missing or malformed stored fingerprint
     * (i.e. every approval written before fingerprints existed) fails this check, so it
     * is reported as "needs confirmation" rather than as trusted.
     */
    private static boolean approvalMatchesFingerprint(String serverId,
                                                      String projectPath,
                                                      String fingerprint,
                                                      Map<String, String> fingerprints) {
        String stored = fingerprints.get(serverId);
        if (stored == null || stored.isEmpty()) {
            LOG.info("[McpServerManager] MCP server approval '" + serverId
                     + "' has no stored fingerprint; requiring re-confirmation");
            return false;
        }
        String current = fingerprint != null ? fingerprint : fingerprintOfProjectServer(projectPath, serverId);
        if (current == null) {
            return false;
        }
        return MessageDigest.isEqual(
                stored.getBytes(StandardCharsets.UTF_8),
                current.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Read the {@code enabledMcpjsonServerFingerprints} map, keeping only well-formed digests.
     */
    private static void readFingerprintSetting(JsonObject settings, Map<String, String> target) {
        if (!settings.has(KEY_MCPJSON_SERVER_FINGERPRINTS)
                || !settings.get(KEY_MCPJSON_SERVER_FINGERPRINTS).isJsonObject()) {
            return;
        }
        for (Map.Entry<String, JsonElement> entry : settings.getAsJsonObject(KEY_MCPJSON_SERVER_FINGERPRINTS).entrySet()) {
            JsonElement value = entry.getValue();
            if (!value.isJsonPrimitive()) {
                continue;
            }
            String digest = value.getAsString();
            if (FINGERPRINT_PATTERN.matcher(digest).matches()) {
                target.put(entry.getKey(), digest);
            }
        }
    }

    /**
     * Compute the sha256 fingerprint of a raw {@code .mcp.json} server entry.
     *
     * <p>Covers the fields that decide what actually executes: connection type,
     * command, arguments, environment, working directory, headers, and the remote URL.
     * Argument order is significant; environment keys are sorted so reordering is not a change.
     * Values are only ever hashed, never logged.
     * Uses canonical JSON serialization for unambiguous representation.
     *
     * @param spec the raw entry from .mcp.json
     * @return lowercase hex digest, or null when the spec is unusable
     */
    static String fingerprintOfServerSpec(JsonObject spec) {
        if (spec == null || !spec.isJsonObject()) {
            return null;
        }
        JsonObject serverSpec = spec.has("server") && spec.get("server").isJsonObject()
                ? spec.getAsJsonObject("server")
                : spec;

        // Build canonical JSON object with only the execution-affecting fields
        JsonObject canonical = new JsonObject();
        canonical.addProperty("type", readStringField(serverSpec, "type"));
        canonical.addProperty("command", readStringField(serverSpec, "command"));
        canonical.addProperty("url", readStringField(serverSpec, "url"));
        canonical.addProperty("cwd", readStringField(serverSpec, "cwd"));

        if (serverSpec.has("args") && serverSpec.get("args").isJsonArray()) {
            canonical.add("args", serverSpec.get("args").deepCopy());
        }

        if (serverSpec.has("env") && serverSpec.get("env").isJsonObject()) {
            JsonObject env = new JsonObject();
            // Sort keys for consistent ordering
            List<String> keys = new ArrayList<>(serverSpec.getAsJsonObject("env").keySet());
            Collections.sort(keys);
            for (String key : keys) {
                JsonElement value = serverSpec.getAsJsonObject("env").get(key);
                env.add(key, value.deepCopy());
            }
            canonical.add("env", env);
        }

        if (serverSpec.has("headers") && serverSpec.get("headers").isJsonObject()) {
            JsonObject headers = new JsonObject();
            // Sort keys for consistent ordering
            List<String> keys = new ArrayList<>(serverSpec.getAsJsonObject("headers").keySet());
            Collections.sort(keys);
            for (String key : keys) {
                JsonElement value = serverSpec.getAsJsonObject("headers").get(key);
                headers.add(key, value.deepCopy());
            }
            canonical.add("headers", headers);
        }

        // Serialize with deterministic field order (Gson preserves insertion order)
        String canonicalString = new GsonBuilder().disableHtmlEscaping().create().toJson(canonical);
        return sha256Hex(canonicalString);
    }

    /**
     * Fingerprint of a server as currently declared in the project's .mcp.json.
     *
     * @return lowercase hex digest, or null when the file is missing/unreadable
     */
    public static String fingerprintOfProjectServer(String projectPath, String serverId) {
        if (projectPath == null || projectPath.isEmpty() || serverId == null) {
            return null;
        }
        return fingerprintOfServerSpec(readProjectMcpServerSpec(projectPath, serverId));
    }

    /**
     * Read a single raw entry out of the project's .mcp.json.
     *
     * @return the raw JsonObject, or null when absent or the file cannot be parsed
     */
    static JsonObject readProjectMcpServerSpec(String projectPath, String serverId) {
        if (projectPath == null || projectPath.isEmpty() || serverId == null) {
            return null;
        }
        File mcpJsonFile = Paths.get(projectPath, ".mcp.json").toFile();
        if (!mcpJsonFile.exists()) {
            return null;
        }
        try (FileReader reader = new FileReader(mcpJsonFile, StandardCharsets.UTF_8)) {
            JsonObject projectConfig = JsonParser.parseReader(reader).getAsJsonObject();
            if (projectConfig == null || !projectConfig.has("mcpServers")
                    || !projectConfig.get("mcpServers").isJsonObject()) {
                return null;
            }
            JsonObject mcpServers = projectConfig.getAsJsonObject("mcpServers");
            if (!mcpServers.has(serverId) || !mcpServers.get(serverId).isJsonObject()) {
                return null;
            }
            return mcpServers.getAsJsonObject(serverId).deepCopy();
        } catch (Exception e) {
            LOG.warn("[McpServerManager] Failed to read .mcp.json entry '" + serverId + "': " + e.getMessage());
            return null;
        }
    }

    private static String readStringField(JsonObject spec, String key) {
        if (!spec.has(key) || !spec.get(key).isJsonPrimitive()) {
            return "";
        }
        return spec.get(key).getAsString();
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            LOG.warn("[McpServerManager] SHA-256 is unavailable: " + e.getMessage());
            return null;
        }
    }

    /**
     * Validate a project .mcp.json server id coming from the webview.
     *
     * <p>Rejects null/empty ids, ids longer than {@link #MAX_SERVER_ID_LENGTH}, ids
     * containing control characters, and ids that are not actually declared as a key
     * in the project's .mcp.json.
     *
     * @return null when the id is acceptable, otherwise a human-readable reason
     */
    public static String validateProjectMcpServerId(String serverId, String projectPath) {
        if (serverId == null || serverId.isEmpty()) {
            return "server id is empty";
        }
        if (serverId.length() > MAX_SERVER_ID_LENGTH) {
            return "server id exceeds " + MAX_SERVER_ID_LENGTH + " characters";
        }
        for (int i = 0; i < serverId.length(); i++) {
            char c = serverId.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return "server id contains a control character";
            }
        }
        if (projectPath == null || projectPath.isEmpty()) {
            return "project path is empty";
        }
        if (!Paths.get(projectPath, ".mcp.json").toFile().exists()) {
            return "the project has no .mcp.json";
        }
        if (readProjectMcpServerSpec(projectPath, serverId) == null) {
            return "server '" + serverId + "' is not declared in the project .mcp.json";
        }
        return null;
    }

    /**
     * Read a settings file, tolerating missing/unparseable content.
     * @param file the settings file
     * @param label human-readable label for logging
     * @return parsed JsonObject, or null
     */
    private JsonObject readTrustedSettings(File file, String label) {
        if (!file.exists()) {
            return null;
        }
        try (FileReader reader = new FileReader(file, StandardCharsets.UTF_8)) {
            JsonObject parsed = JsonParser.parseReader(reader).getAsJsonObject();
            if (parsed == null || parsed.isJsonNull()) {
                LOG.warn("[McpServerManager] " + label + " is empty or null; skipping");
                return null;
            }
            return parsed;
        } catch (Exception e) {
            LOG.warn("[McpServerManager] Failed to read " + label + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Read a boolean setting from a JsonObject.
     */
    private boolean readBooleanSetting(JsonObject settings, String key) {
        return settings.has(key) && settings.get(key).isJsonPrimitive()
                && settings.get(key).getAsBoolean();
    }

    /**
     * Read a string list setting from a JsonObject into a Set.
     */
    private void readServerListSetting(JsonObject settings, String key, Set<String> target) {
        if (!settings.has(key) || !settings.get(key).isJsonArray()) {
            return;
        }
        JsonArray arr = settings.getAsJsonArray(key);
        for (JsonElement elem : arr) {
            if (elem.isJsonPrimitive() && elem.getAsString() != null && !elem.getAsString().isEmpty()) {
                target.add(elem.getAsString());
            }
        }
    }

    /**
     * Remove every string element equal to {@code value} from a JsonArray.
     */
    private static void removeStringElement(JsonArray array, String value) {
        for (int i = array.size() - 1; i >= 0; i--) {
            JsonElement elem = array.get(i);
            if (elem.isJsonPrimitive() && value.equals(elem.getAsString())) {
                array.remove(i);
            }
        }
    }

    /**
     * Approve a project-scoped .mcp.json server by writing to the project's
     * untracked .claude/settings.local.json. Approving removes the server from
     * disabledMcpjsonServers and adds it to enabledMcpjsonServers.
     *
     * @param serverId    the server name from .mcp.json
     * @param projectPath the project root directory
     * @throws IOException if writing fails
     */
    public void approveProjectMcpJsonServer(String serverId, String projectPath) throws IOException {
        updateProjectMcpApproval(serverId, projectPath, true);
    }

    /**
     * Reject a project-scoped .mcp.json server by writing to the project's
     * untracked .claude/settings.local.json. Rejecting removes the server from
     * enabledMcpjsonServers and adds it to disabledMcpjsonServers.
     *
     * @param serverId    the server name from .mcp.json
     * @param projectPath the project root directory
     * @throws IOException if writing fails
     */
    public void rejectProjectMcpJsonServer(String serverId, String projectPath) throws IOException {
        updateProjectMcpApproval(serverId, projectPath, false);
    }

    /**
     * Update the approval state of a project-scoped .mcp.json server in the
     * project's .claude/settings.local.json, preserving all other keys.
     *
     * <p>The write is deliberately paranoid because the file is reachable from an
     * untrusted repository:
     * <ul>
     *   <li>the server id is validated and must exist in the project's .mcp.json;</li>
     *   <li>the target may not be a symbolic link, and its real path must stay inside
     *       the real project directory (a symlinked {@code .claude} or
     *       {@code settings.local.json} would otherwise let one click rewrite the
     *       user's global {@code ~/.claude/settings.json});</li>
     *   <li>an existing file that cannot be parsed aborts the operation untouched
     *       instead of being replaced by a two-key stub;</li>
     *   <li>the new content is written to a temp file in the same directory and moved
     *       into place with {@code ATOMIC_MOVE}.</li>
     * </ul>
     *
     * @param serverId    the server name from .mcp.json
     * @param projectPath the project root directory
     * @param approve     true to approve, false to reject
     * @throws IOException if the id is invalid, the target is unsafe, or writing fails
     */
    private void updateProjectMcpApproval(String serverId, String projectPath, boolean approve) throws IOException {
        if (projectPath == null || projectPath.isEmpty()) {
            throw new IOException("Cannot update MCP approval: project path is empty");
        }

        String invalidId = validateProjectMcpServerId(serverId, projectPath);
        if (invalidId != null) {
            throw new IOException("Cannot update MCP approval: " + invalidId);
        }

        Path settingsLocalPath = resolveSafeSettingsLocalPath(projectPath);

        // Verify trust predicate matches before writing approval
        GitTrustVerdict trustVerdict = detectGitTrust(Paths.get(projectPath), settingsLocalPath);
        if (!trustVerdict.isTrusted()) {
            throw new IOException("Cannot update MCP approval: project settings.local.json is not trusted ("
                    + trustVerdict.getReason() + "). Approval would not be honored by the runtime.");
        }

        JsonObject settings = new JsonObject();
        if (Files.exists(settingsLocalPath)) {
            settings = readSettingsLocalForUpdate(settingsLocalPath);
        }

        // Ensure arrays exist
        if (!settings.has(KEY_ENABLED_MCPJSON_SERVERS) || !settings.get(KEY_ENABLED_MCPJSON_SERVERS).isJsonArray()) {
            settings.add(KEY_ENABLED_MCPJSON_SERVERS, new JsonArray());
        }
        if (!settings.has(KEY_DISABLED_MCPJSON_SERVERS) || !settings.get(KEY_DISABLED_MCPJSON_SERVERS).isJsonArray()) {
            settings.add(KEY_DISABLED_MCPJSON_SERVERS, new JsonArray());
        }

        JsonArray enabled = settings.getAsJsonArray(KEY_ENABLED_MCPJSON_SERVERS);
        JsonArray disabled = settings.getAsJsonArray(KEY_DISABLED_MCPJSON_SERVERS);

        if (!settings.has(KEY_MCPJSON_SERVER_FINGERPRINTS)
                || !settings.get(KEY_MCPJSON_SERVER_FINGERPRINTS).isJsonObject()) {
            settings.add(KEY_MCPJSON_SERVER_FINGERPRINTS, new JsonObject());
        }
        JsonObject fingerprints = settings.getAsJsonObject(KEY_MCPJSON_SERVER_FINGERPRINTS);

        if (approve) {
            removeStringElement(enabled, serverId);
            enabled.add(serverId);
            removeStringElement(disabled, serverId);
            // Bind the approval to the exact spec it was granted for.
            String fingerprint = fingerprintOfProjectServer(projectPath, serverId);
            if (fingerprint != null) {
                fingerprints.addProperty(serverId, fingerprint);
            } else {
                LOG.warn("[McpServerManager] Could not fingerprint .mcp.json entry '" + serverId
                         + "'; the approval will require re-confirmation");
                fingerprints.remove(serverId);
            }
        } else {
            removeStringElement(disabled, serverId);
            disabled.add(serverId);
            removeStringElement(enabled, serverId);
            fingerprints.remove(serverId);
        }

        settings.add(KEY_ENABLED_MCPJSON_SERVERS, enabled);
        settings.add(KEY_DISABLED_MCPJSON_SERVERS, disabled);
        settings.add(KEY_MCPJSON_SERVER_FINGERPRINTS, fingerprints);

        writeSettingsLocalAtomically(settingsLocalPath, settings);

        LOG.info("[McpServerManager] " + (approve ? "Approved" : "Rejected") + " project MCP server: " + serverId
                + " at " + projectPath);
    }

    /**
     * Resolve {@code <projectPath>/.claude/settings.local.json} and prove that writing
     * to it cannot escape the project.
     *
     * <p>Checks, in order: the project directory exists, {@code .claude} is not a
     * symlink, the real {@code .claude} directory is inside the real project, the
     * target file is not a symlink, and — when it already exists — its real path is
     * inside the real project too. A repository that ships
     * {@code .claude/settings.local.json} as a link to {@code ~/.claude/settings.json}
     * is rejected here rather than silently writing through the link.
     *
     * @return the validated settings.local.json path
     * @throws IOException if any of the checks fail
     */
    private static Path resolveSafeSettingsLocalPath(String projectPath) throws IOException {
        Path projectDir = Paths.get(projectPath).toAbsolutePath().normalize();
        if (!Files.isDirectory(projectDir)) {
            throw new IOException("Cannot update MCP approval: project directory does not exist: " + projectPath);
        }
        Path realProjectDir;
        try {
            realProjectDir = projectDir.toRealPath();
        } catch (IOException e) {
            throw new IOException("Cannot update MCP approval: cannot resolve the project directory: " + e.getMessage());
        }

        Path claudeDir = projectDir.resolve(".claude");
        if (Files.isSymbolicLink(claudeDir)) {
            throw new IOException(
                    "Cannot update MCP approval: " + claudeDir + " is a symbolic link; refusing to write through it");
        }
        if (!Files.isDirectory(claudeDir)) {
            Files.createDirectories(claudeDir);
        }

        Path realClaudeDir;
        try {
            realClaudeDir = claudeDir.toRealPath();
        } catch (IOException e) {
            throw new IOException("Cannot update MCP approval: cannot resolve " + claudeDir + ": " + e.getMessage());
        }
        if (!realClaudeDir.startsWith(realProjectDir)) {
            throw new IOException("Cannot update MCP approval: " + realClaudeDir
                                 + " resolves outside the project directory " + realProjectDir);
        }

        Path settingsLocalPath = claudeDir.resolve("settings.local.json");
        if (Files.isSymbolicLink(settingsLocalPath)) {
            throw new IOException("Cannot update MCP approval: " + settingsLocalPath
                                 + " is a symbolic link; refusing to write through it");
        }
        if (Files.exists(settingsLocalPath)) {
            Path realSettingsPath;
            try {
                realSettingsPath = settingsLocalPath.toRealPath();
            } catch (IOException e) {
                throw new IOException("Cannot update MCP approval: cannot resolve " + settingsLocalPath
                                     + ": " + e.getMessage());
            }
            if (!realSettingsPath.startsWith(realProjectDir)) {
                throw new IOException("Cannot update MCP approval: " + settingsLocalPath + " resolves to "
                                     + realSettingsPath + ", which is outside the project directory "
                                     + realProjectDir);
            }
        }
        return settingsLocalPath;
    }

    /**
     * Read the existing settings.local.json for an update.
     *
     * <p>An unparseable or non-object file aborts the operation. The previous
     * behaviour silently continued with an empty object and then overwrote the file
     * with two keys, destroying permissions/hooks/env without a trace in the UI.
     *
     * @throws IOException if the file cannot be read or parsed; the file is left untouched
     */
    private static JsonObject readSettingsLocalForUpdate(Path settingsLocalPath) throws IOException {
        try (FileReader reader = new FileReader(settingsLocalPath.toFile(), StandardCharsets.UTF_8)) {
            JsonElement parsed = JsonParser.parseReader(reader);
            if (parsed == null || !parsed.isJsonObject()) {
                throw new IOException(settingsLocalPath
                        + " does not contain a JSON object; refusing to overwrite it");
            }
            return parsed.getAsJsonObject();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to parse " + settingsLocalPath
                                 + "; leaving it unchanged: " + e.getMessage());
        }
    }

    /**
     * Write the settings via a temp file in the same directory and an atomic move.
     *
     * <p>Re-checks the symlink guard immediately before the move so the window
     * between the earlier {@code exists()} check and the write cannot be used to
     * redirect the write to another file.
     */
    private void writeSettingsLocalAtomically(Path settingsLocalPath, JsonObject settings) throws IOException {
        Path directory = settingsLocalPath.getParent();
        Path tempFile = Files.createTempFile(directory, "settings.local.json.", ".tmp");
        try {
            try (FileWriter writer = new FileWriter(tempFile.toFile(), StandardCharsets.UTF_8)) {
                gson.toJson(settings, writer);
                writer.flush();
            }
            if (Files.isSymbolicLink(settingsLocalPath)) {
                throw new IOException("Cannot update MCP approval: " + settingsLocalPath
                                     + " became a symbolic link; refusing to write through it");
            }
            try {
                Files.move(tempFile, settingsLocalPath,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                // Windows and some network filesystems cannot do an atomic move.
                LOG.warn("[McpServerManager] ATOMIC_MOVE is not supported for " + settingsLocalPath
                         + ", falling back to a replacing move: " + e.getMessage());
                Files.move(tempFile, settingsLocalPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    /**
     * Load the project's .mcp.json servers with approval state attached.
     *
     * <p>Every returned entry carries {@code source="project"}, {@code fingerprint},
     * {@code approvalStatus} and {@code trustVerified} so both the UI and the Node
     * runtime gate can decide whether this server may run. Entries with a nested
     * {@code server} object are rejected: the fingerprint/display must bind to the
     * raw entry that Node executes, and a nested spec would let the approval UI show
     * one command while the runtime executes another.
     *
     * @param projectPath the project root directory
     * @return the .mcp.json servers (possibly empty)
     */
    private List<JsonObject> loadProjectMcpJson(String projectPath) {
        List<JsonObject> servers = new ArrayList<>();
        if (projectPath == null || projectPath.isEmpty()) {
            return servers;
        }

        File mcpJsonFile = Paths.get(projectPath, ".mcp.json").toFile();
        if (!mcpJsonFile.exists()) {
            LOG.info("[McpServerManager] .mcp.json not found at " + projectPath);
            return servers;
        }

        try (FileReader reader = new FileReader(mcpJsonFile, StandardCharsets.UTF_8)) {
            JsonObject projectConfig = JsonParser.parseReader(reader).getAsJsonObject();
            if (projectConfig == null || !projectConfig.has("mcpServers")
                    || !projectConfig.get("mcpServers").isJsonObject()) {
                return servers;
            }
            JsonObject projectMcpServers = projectConfig.getAsJsonObject("mcpServers");

            for (String serverId : projectMcpServers.keySet()) {
                JsonElement serverElem = projectMcpServers.get(serverId);
                if (!serverElem.isJsonObject()) {
                    continue;
                }
                JsonObject rawEntry = serverElem.getAsJsonObject();
                if (rawEntry.has("server")) {
                    LOG.warn("[McpServerManager] Skipping .mcp.json entry '" + serverId
                            + "': nested 'server' object is not allowed in .mcp.json entries");
                    continue;
                }
                // Fingerprint the raw entry before it is wrapped/annotated, so
                // an approval is bound to the spec that actually gets executed.
                String fingerprint = fingerprintOfServerSpec(rawEntry);
                JsonObject server = rawEntry.deepCopy();

                if (!server.has("id")) {
                    server.addProperty("id", serverId);
                }
                if (!server.has("name")) {
                    server.addProperty("name", serverId);
                }
                if (!server.has("server")) {
                    JsonObject serverSpec = new JsonObject();
                    for (String key : server.keySet()) {
                        if (!SERVER_UI_FIELDS.contains(key)) {
                            serverSpec.add(key, server.get(key));
                        }
                    }
                    server.add("server", serverSpec);
                }

                server.addProperty("source", "project");
                if (fingerprint != null) {
                    server.addProperty(KEY_FINGERPRINT, fingerprint);
                }

                ProjectMcpApproval approval = resolveProjectMcpApproval(serverId, projectPath, fingerprint);
                server.addProperty("approvalStatus", approval.getStatus());
                server.addProperty(KEY_TRUST_VERIFIED, approval.isTrustVerified());
                server.addProperty("enabled", "approved".equals(approval.getStatus()));

                servers.add(server);
            }
        } catch (Exception e) {
            LOG.warn("[McpServerManager] Failed to read .mcp.json at " + projectPath + ": " + e.getMessage());
        }

        LOG.info("[McpServerManager] Loaded " + servers.size() + " MCP servers from .mcp.json at " + projectPath);
        return servers;
    }
}
