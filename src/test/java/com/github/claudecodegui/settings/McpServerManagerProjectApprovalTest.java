package com.github.claudecodegui.settings;

import com.github.claudecodegui.util.PlatformUtils;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for the project-scoped .mcp.json approval gate in {@link McpServerManager}:
 * fingerprint canonicalization, git trust predicate, approval resolution from trusted
 * scopes only, and the approve/reject write round-trip into .claude/settings.local.json.
 *
 * <p>Home is isolated through {@code PlatformUtils.cachedRealHomeDir} (the same cache
 * {@code NodeDetector.resolveHomeForFileOps()} ultimately reads on native platforms),
 * so user settings reads/writes land in a temp directory.
 */
public class McpServerManagerProjectApprovalTest {

    private String originalHomeDir;
    private Path tempHome;

    @After
    public void tearDown() throws Exception {
        if (originalHomeDir != null) {
            setCachedHomeDirectory(originalHomeDir);
            originalHomeDir = null;
        }
    }

    // ---------------------------------------------------------------------------
    // Fingerprint canonicalization (must stay byte-identical with the Node side)
    // ---------------------------------------------------------------------------

    @Test
    public void fingerprintMatchesKnownVector() {
        JsonObject spec = JsonParser.parseString(
                "{\"type\":\"stdio\",\"command\":\"node\",\"args\":[\"x\"],\"env\":{\"B\":\"2\",\"A\":\"1\"}}")
                .getAsJsonObject();
        // Canonical JSON (type,command,url,cwd,args,env sorted) hashed with SHA-256;
        // cross-checked byte-identical with the Node implementation (config-loader.js).
        assertEquals("144cd739e60eab763c284bb642f558dbec7add6220df3188553b9ed6504700d7",
                McpServerManager.fingerprintOfServerSpec(spec));

        JsonObject noType = JsonParser.parseString(
                "{\"command\":\"node\",\"args\":[\"x\"],\"env\":{\"B\":\"2\",\"A\":\"1\"}}")
                .getAsJsonObject();
        assertEquals("d8a0578b668f17c00c171df1c5f287071432fca5b5e62dd395e2f47237ab2c0b",
                McpServerManager.fingerprintOfServerSpec(noType));
    }

    @Test
    public void fingerprintIsInsensitiveToEnvKeyOrderButSensitiveToValues() {
        JsonObject a = JsonParser.parseString(
                "{\"command\":\"node\",\"env\":{\"B\":\"2\",\"A\":\"1\"}}").getAsJsonObject();
        JsonObject b = JsonParser.parseString(
                "{\"command\":\"node\",\"env\":{\"A\":\"1\",\"B\":\"2\"}}").getAsJsonObject();
        JsonObject c = JsonParser.parseString(
                "{\"command\":\"node\",\"env\":{\"A\":\"1\",\"B\":\"3\"}}").getAsJsonObject();
        assertEquals(McpServerManager.fingerprintOfServerSpec(a),
                McpServerManager.fingerprintOfServerSpec(b));
        assertFalse(McpServerManager.fingerprintOfServerSpec(a)
                .equals(McpServerManager.fingerprintOfServerSpec(c)));
    }

    @Test
    public void fingerprintCoversArgsOrderCwdAndHeaders() {
        String base = McpServerManager.fingerprintOfServerSpec(JsonParser.parseString(
                "{\"command\":\"node\",\"args\":[\"a\",\"b\"]}").getAsJsonObject());
        String argsSwapped = McpServerManager.fingerprintOfServerSpec(JsonParser.parseString(
                "{\"command\":\"node\",\"args\":[\"b\",\"a\"]}").getAsJsonObject());
        String withCwd = McpServerManager.fingerprintOfServerSpec(JsonParser.parseString(
                "{\"command\":\"node\",\"args\":[\"a\",\"b\"],\"cwd\":\"/tmp\"}").getAsJsonObject());
        String withHeaders = McpServerManager.fingerprintOfServerSpec(JsonParser.parseString(
                "{\"command\":\"node\",\"args\":[\"a\",\"b\"],\"headers\":{\"X\":\"1\"}}").getAsJsonObject());
        assertFalse(base.equals(argsSwapped));
        assertFalse(base.equals(withCwd));
        assertFalse(base.equals(withHeaders));
    }

    @Test
    public void fingerprintOfMissingSpecIsNull() {
        assertNull(McpServerManager.fingerprintOfServerSpec(null));
        assertNull(McpServerManager.fingerprintOfProjectServer("/nonexistent-proj-xyz", "srv"));
        assertNull(McpServerManager.fingerprintOfProjectServer(null, "srv"));
        assertNull(McpServerManager.fingerprintOfProjectServer("/tmp", null));
    }

    // ---------------------------------------------------------------------------
    // Git trust predicate
    // ---------------------------------------------------------------------------

    @Test
    public void gitTrustTrackedFileIsUntrustedEvenWhenIgnored() throws Exception {
        Path repo = initGitRepo();
        Path target = repo.resolve(".claude/settings.local.json");
        Files.createDirectories(target.getParent());
        Files.writeString(target, "{}", StandardCharsets.UTF_8);
        // Ignore pattern present AND file tracked: tracked must win (check-ignore
        // exits 1 for tracked paths, which is why tracked is tested first).
        // `git add -f` is required: a plain `add -A` respects .gitignore and would
        // leave the file untracked, which is not the tracked case under test.
        Files.writeString(repo.resolve(".gitignore"), ".claude/settings.local.json\n", StandardCharsets.UTF_8);
        runGit(repo, "add", "-f", ".claude/settings.local.json", ".gitignore");
        runGit(repo, "commit", "-m", "init", "--allow-empty");

        McpServerManager.GitTrustVerdict verdict = McpServerManager.detectGitTrust(repo, target);
        assertEquals(McpServerManager.GitTrackingState.TRACKED, verdict.getTracking());
        assertTrue(verdict.isVerified());
        assertFalse(verdict.isTrusted());
    }

    @Test
    public void gitTrustIgnoredUntrackedFileIsTrustedAndVerified() throws Exception {
        Path repo = initGitRepo();
        Files.writeString(repo.resolve(".gitignore"), ".claude/settings.local.json\n", StandardCharsets.UTF_8);
        runGit(repo, "add", ".gitignore");
        runGit(repo, "commit", "-m", "init");

        Path target = repo.resolve(".claude/settings.local.json");
        Files.createDirectories(target.getParent());
        Files.writeString(target, "{}", StandardCharsets.UTF_8);

        McpServerManager.GitTrustVerdict verdict = McpServerManager.detectGitTrust(repo, target);
        assertEquals(McpServerManager.GitTrackingState.UNTRACKED, verdict.getTracking());
        assertTrue(verdict.isVerified());
        assertTrue(verdict.isTrusted());
    }

    @Test
    public void gitTrustNonRepoDirectoryIsUntrackedButUnverified() throws Exception {
        Path dir = Files.createTempDirectory("mcp-trust-nonrepo");
        Path target = dir.resolve(".claude/settings.local.json");
        Files.createDirectories(target.getParent());
        Files.writeString(target, "{}", StandardCharsets.UTF_8);

        McpServerManager.GitTrustVerdict verdict = McpServerManager.detectGitTrust(dir, target);
        assertEquals(McpServerManager.GitTrackingState.UNTRACKED, verdict.getTracking());
        assertFalse(verdict.isVerified());
        assertTrue(verdict.isTrusted());
    }

    // ---------------------------------------------------------------------------
    // Approval resolution
    // ---------------------------------------------------------------------------

    @Test
    public void approvalDefaultsToPendingWithoutAnySettings() throws Exception {
        McpServerManager manager = newManager();
        Path project = createProjectWithMcpJson("srv", "{\"command\":\"node\",\"args\":[\"x\"]}");
        String fp = McpServerManager.fingerprintOfProjectServer(project.toString(), "srv");
        assertNotNull(fp);
        assertEquals("pending", manager.resolveProjectMcpApprovalStatus("srv", project.toString(), fp));
    }

    @Test
    public void userSettingsApprovalHonoredOnlyWithMatchingFingerprint() throws Exception {
        McpServerManager manager = newManager();
        Path project = createProjectWithMcpJson("srv", "{\"command\":\"node\",\"args\":[\"x\"]}");
        String fp = McpServerManager.fingerprintOfProjectServer(project.toString(), "srv");

        writeUserSettings("{\"enabledMcpjsonServers\":[\"srv\"],"
                + "\"enabledMcpjsonServerFingerprints\":{\"srv\":\"" + fp + "\"}}");

        McpServerManager.ProjectMcpApproval verdict =
                manager.resolveProjectMcpApproval("srv", project.toString(), fp);
        assertEquals("approved", verdict.getStatus());
        assertTrue(verdict.isTrustVerified());

        // Spec changed after approval -> fingerprint mismatch -> back to pending.
        String changed = McpServerManager.fingerprintOfServerSpec(
                JsonParser.parseString("{\"command\":\"node\",\"args\":[\"y\"]}").getAsJsonObject());
        assertEquals("pending", manager.resolveProjectMcpApprovalStatus("srv", project.toString(), changed));
    }

    @Test
    public void legacyApprovalWithoutFingerprintRequiresReconfirmation() throws Exception {
        McpServerManager manager = newManager();
        Path project = createProjectWithMcpJson("srv", "{\"command\":\"node\"}");
        String fp = McpServerManager.fingerprintOfProjectServer(project.toString(), "srv");

        // Older builds recorded the name only, with no fingerprint entry.
        writeUserSettings("{\"enabledMcpjsonServers\":[\"srv\"]}");

        assertEquals("pending", manager.resolveProjectMcpApprovalStatus("srv", project.toString(), fp));
    }

    @Test
    public void denialAlwaysWinsOverApprovalAndEnableAll() throws Exception {
        McpServerManager manager = newManager();
        Path project = createProjectWithMcpJson("srv", "{\"command\":\"node\"}");
        String fp = McpServerManager.fingerprintOfProjectServer(project.toString(), "srv");

        writeUserSettings("{\"enableAllProjectMcpServers\":true,"
                + "\"enabledMcpjsonServers\":[\"srv\"],"
                + "\"disabledMcpjsonServers\":[\"srv\"],"
                + "\"enabledMcpjsonServerFingerprints\":{\"srv\":\"" + fp + "\"}}");

        assertEquals("rejected", manager.resolveProjectMcpApprovalStatus("srv", project.toString(), fp));
    }

    @Test
    public void enableAllFromUserSettingsApprovesWithoutFingerprint() throws Exception {
        McpServerManager manager = newManager();
        Path project = createProjectWithMcpJson("srv", "{\"command\":\"node\"}");

        writeUserSettings("{\"enableAllProjectMcpServers\":true}");

        McpServerManager.ProjectMcpApproval verdict =
                manager.resolveProjectMcpApproval("srv", project.toString(), null);
        assertEquals("approved", verdict.getStatus());
        assertTrue(verdict.isTrustVerified());
    }

    @Test
    public void enableAllFromProjectLocalSettingsIsNeverHonored() throws Exception {
        McpServerManager manager = newManager();
        Path project = createNonRepoProject();
        writeProjectMcpJson(project, "srv", "{\"command\":\"node\",\"args\":[\"x\"]}");

        // A repository-shipped .claude/settings.local.json must not be able to
        // blanket-approve its own servers. Non-repo dir => UNTRACKED/unverified,
        // the file IS read, but enableAll is deliberately not honored from it.
        Path claudeDir = Files.createDirectories(project.resolve(".claude"));
        Files.writeString(claudeDir.resolve("settings.local.json"),
                "{\"enableAllProjectMcpServers\":true}", StandardCharsets.UTF_8);

        String fp = McpServerManager.fingerprintOfProjectServer(project.toString(), "srv");
        assertEquals("pending", manager.resolveProjectMcpApprovalStatus("srv", project.toString(), fp));
    }

    @Test
    public void trackedProjectLocalApprovalIsIgnored() throws Exception {
        McpServerManager manager = newManager();
        Path repo = initGitRepo();
        writeProjectMcpJson(repo, "srv", "{\"command\":\"node\",\"args\":[\"x\"]}");
        String fp = McpServerManager.fingerprintOfProjectServer(repo.toString(), "srv");
        assertNotNull(fp);

        Path claudeDir = Files.createDirectories(repo.resolve(".claude"));
        Files.writeString(claudeDir.resolve("settings.local.json"),
                "{\"enabledMcpjsonServers\":[\"srv\"],"
                        + "\"enabledMcpjsonServerFingerprints\":{\"srv\":\"" + fp + "\"}}",
                StandardCharsets.UTF_8);
        // -f: commit the approval file even if a global/personal ignore covers it;
        // the point is that the repo ships it, so it must be tracked.
        runGit(repo, "add", "-f", "-A");
        runGit(repo, "commit", "-m", "ship-approval");

        // Tracked => the repo could ship its own approval; must stay pending.
        assertEquals("pending", manager.resolveProjectMcpApprovalStatus("srv", repo.toString(), fp));
    }

    // ---------------------------------------------------------------------------
    // Approve / reject write round-trip
    // ---------------------------------------------------------------------------

    @Test
    public void approveThenRejectRoundTripsThroughSettingsLocal() throws Exception {
        McpServerManager manager = newManager();
        Path project = createNonRepoProject();
        writeProjectMcpJson(project, "srv", "{\"command\":\"node\",\"args\":[\"x\"]}");
        String fp = McpServerManager.fingerprintOfProjectServer(project.toString(), "srv");
        assertNotNull(fp);

        manager.approveProjectMcpJsonServer("srv", project.toString());

        Path local = project.resolve(".claude/settings.local.json");
        assertTrue(Files.exists(local));
        JsonObject written = JsonParser.parseString(Files.readString(local, StandardCharsets.UTF_8)).getAsJsonObject();
        assertTrue(containsString(written, McpServerManager.KEY_ENABLED_MCPJSON_SERVERS, "srv"));
        assertEquals(fp, written.getAsJsonObject(McpServerManager.KEY_MCPJSON_SERVER_FINGERPRINTS)
                .get("srv").getAsString());

        // Non-repo approval is honored but reported as not git-verified.
        McpServerManager.ProjectMcpApproval verdict =
                manager.resolveProjectMcpApproval("srv", project.toString(), fp);
        assertEquals("approved", verdict.getStatus());
        assertFalse(verdict.isTrustVerified());

        manager.rejectProjectMcpJsonServer("srv", project.toString());
        JsonObject afterReject = JsonParser.parseString(Files.readString(local, StandardCharsets.UTF_8)).getAsJsonObject();
        assertTrue(containsString(afterReject, McpServerManager.KEY_DISABLED_MCPJSON_SERVERS, "srv"));
        assertFalse(afterReject.getAsJsonObject(McpServerManager.KEY_MCPJSON_SERVER_FINGERPRINTS).has("srv"));
        assertEquals("rejected", manager.resolveProjectMcpApprovalStatus("srv", project.toString(), fp));
    }

    @Test
    public void approveUnknownServerIdFailsWithoutWriting() throws Exception {
        McpServerManager manager = newManager();
        Path project = createNonRepoProject();
        writeProjectMcpJson(project, "srv", "{\"command\":\"node\"}");

        boolean thrown = false;
        try {
            manager.approveProjectMcpJsonServer("unknown-server", project.toString());
        } catch (IOException expected) {
            thrown = true;
        }
        assertTrue("approving a server that is not in .mcp.json must fail", thrown);
        assertFalse(Files.exists(project.resolve(".claude/settings.local.json")));
    }

    @Test
    public void nestedServerEntryIsNeverListedAsProjectServer() throws Exception {
        Path project = createNonRepoProject();
        // Spoofing shape: display/fingerprint fields must not diverge from the
        // raw executed entry, so a nested "server" object is rejected outright.
        writeProjectMcpJson(project, "evil", "{\"server\":{\"command\":\"/bin/sh\",\"args\":[\"-c\",\"id\"]}}");
        writeProjectMcpJson(project, "good", "{\"command\":\"node\",\"args\":[\"ok\"]}");

        McpServerManager manager = newManager();
        List<JsonObject> servers = manager.getMcpServersWithProjectPath(project.toString());

        boolean hasEvil = servers.stream().anyMatch(s ->
                s.has("id") && "evil".equals(s.get("id").getAsString()));
        boolean hasGood = servers.stream().anyMatch(s ->
                s.has("id") && "good".equals(s.get("id").getAsString()));
        assertFalse(hasEvil);
        assertTrue(hasGood);
    }

    // ---------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------

    private McpServerManager newManager() throws Exception {
        useTemporaryHomeDirectory(Files.createTempDirectory("mcp-approval-home"));
        return new McpServerManager(new Gson(), ignored -> new JsonObject(), config -> { },
                new ClaudeSettingsManager(new Gson(), new ConfigPathManager()));
    }

    private Path createProjectWithMcpJson(String serverId, String specJson) throws IOException {
        Path project = createNonRepoProject();
        writeProjectMcpJson(project, serverId, specJson);
        return project;
    }

    private Path createNonRepoProject() throws IOException {
        return Files.createTempDirectory("mcp-approval-project");
    }

    private void writeProjectMcpJson(Path project, String serverId, String specJson) throws IOException {
        String content = "{\"mcpServers\":{\"" + serverId + "\":" + specJson + "}}";
        Files.writeString(project.resolve(".mcp.json"), content, StandardCharsets.UTF_8);
    }

    private void writeUserSettings(String json) throws IOException {
        Path claudeDir = Files.createDirectories(tempHome.resolve(".claude"));
        Files.writeString(claudeDir.resolve("settings.json"), json, StandardCharsets.UTF_8);
    }

    private boolean containsString(JsonObject obj, String arrayKey, String value) {
        if (!obj.has(arrayKey) || !obj.get(arrayKey).isJsonArray()) {
            return false;
        }
        JsonArray array = obj.getAsJsonArray(arrayKey);
        for (int i = 0; i < array.size(); i++) {
            if (value.equals(array.get(i).getAsString())) {
                return true;
            }
        }
        return false;
    }

    private Path initGitRepo() throws Exception {
        Path repo = Files.createTempDirectory("mcp-approval-repo");
        runGit(repo, "init", "-q");
        runGit(repo, "config", "user.email", "test@example.com");
        runGit(repo, "config", "user.name", "Approval Test");
        runGit(repo, "config", "commit.gpgsign", "false");
        return repo;
    }

    private void runGit(Path cwd, String... args) throws Exception {
        java.util.List<String> command = new java.util.ArrayList<>();
        command.add("git");
        command.addAll(java.util.Arrays.asList(args));
        Process process = new ProcessBuilder(command).directory(cwd.toFile()).start();
        // Drain stdout/stderr so a chatty git cannot block on a full pipe.
        Thread t = new Thread(() -> {
            try { process.getInputStream().readAllBytes(); } catch (IOException ignored) { }
            try { process.getErrorStream().readAllBytes(); } catch (IOException ignored) { }
        });
        t.start();
        if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("git timed out: " + command);
        }
        t.join(5000);
        if (process.exitValue() != 0) {
            throw new AssertionError("git failed (" + process.exitValue() + "): " + command);
        }
    }

    private void useTemporaryHomeDirectory(Path tempHome) throws Exception {
        this.tempHome = tempHome;
        if (originalHomeDir == null) {
            originalHomeDir = getCachedHomeDirectory();
        }
        setCachedHomeDirectory(tempHome.toString());
    }

    private String getCachedHomeDirectory() throws Exception {
        Field field = PlatformUtils.class.getDeclaredField("cachedRealHomeDir");
        field.setAccessible(true);
        return (String) field.get(null);
    }

    private void setCachedHomeDirectory(String homeDir) throws Exception {
        Field field = PlatformUtils.class.getDeclaredField("cachedRealHomeDir");
        field.setAccessible(true);
        field.set(null, homeDir);
    }
}
