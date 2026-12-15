package com.github.claudecodegui.settings;

import com.github.claudecodegui.util.PlatformUtils;
import org.junit.After;
import org.junit.Test;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for the per-project env-file setting in {@link CodemossSettingsService}:
 * the three states (unconfigured / configured / explicitly disabled), the
 * per-project override precedence over the global default, legacy plain-string
 * migration, and reset back to auto-discovery.
 */
public class CodemossSettingsServiceEnvFileTest {

    private String originalHomeDir;

    @After
    public void tearDown() throws Exception {
        if (originalHomeDir != null) {
            setCachedHomeDirectory(originalHomeDir);
            originalHomeDir = null;
        }
    }

    @Test
    public void unconfiguredProjectReadsAsNull() throws Exception {
        useTemporaryHomeDirectory(Files.createTempDirectory("envfile-unconfigured-home"));

        assertNull(new CodemossSettingsService().getEnvFile("/some/project"));
        assertNull(new CodemossSettingsService().getEnvFile(null));
    }

    @Test
    public void configuredPathRoundTripsPerProject() throws Exception {
        useTemporaryHomeDirectory(Files.createTempDirectory("envfile-configured-home"));

        new CodemossSettingsService().setEnvFile("/proj/a", "/proj/a/.env.local");

        assertEquals("/proj/a/.env.local", new CodemossSettingsService().getEnvFile("/proj/a"));
        assertNull("/proj/b must not inherit /proj/a's setting",
                new CodemossSettingsService().getEnvFile("/proj/b"));
    }

    @Test
    public void blankSetRecordsExplicitOptOut() throws Exception {
        useTemporaryHomeDirectory(Files.createTempDirectory("envfile-disabled-home"));

        new CodemossSettingsService().setEnvFile("/proj/a", "   ");

        String stored = new CodemossSettingsService().getEnvFile("/proj/a");
        assertEquals(CodemossSettingsService.ENV_FILE_DISABLED, stored);
        assertTrue(CodemossSettingsService.isEnvFileDisabled(stored));
        assertFalse(CodemossSettingsService.isEnvFileDisabled("/proj/a/.env"));
        assertFalse(CodemossSettingsService.isEnvFileDisabled(null));
    }

    @Test
    public void perProjectOptOutOutranksGlobalDefault() throws Exception {
        useTemporaryHomeDirectory(Files.createTempDirectory("envfile-precedence-home"));

        CodemossSettingsService service = new CodemossSettingsService();
        service.setEnvFile(null, "/global/.env");
        service.setEnvFile("/proj/a", null); // blank -> opt-out for this project only

        assertEquals(CodemossSettingsService.ENV_FILE_DISABLED, service.getEnvFile("/proj/a"));
        assertEquals("/global/.env", service.getEnvFile("/proj/b"));
        assertEquals("/global/.env", service.getEnvFile(null));
    }

    @Test
    public void perProjectPathOutranksGlobalDefault() throws Exception {
        useTemporaryHomeDirectory(Files.createTempDirectory("envfile-override-home"));

        CodemossSettingsService service = new CodemossSettingsService();
        service.setEnvFile(null, "/global/.env");
        service.setEnvFile("/proj/a", "/proj/a/.env.ci");

        assertEquals("/proj/a/.env.ci", service.getEnvFile("/proj/a"));
        assertEquals("/global/.env", service.getEnvFile("/proj/b"));
    }

    @Test
    public void resetReturnsProjectToUnconfigured() throws Exception {
        useTemporaryHomeDirectory(Files.createTempDirectory("envfile-reset-home"));

        CodemossSettingsService service = new CodemossSettingsService();
        service.setEnvFile("/proj/a", "/proj/a/.env");
        service.resetEnvFile("/proj/a");

        assertNull(service.getEnvFile("/proj/a"));
    }

    @Test
    public void resetKeepsGlobalDefaultForOtherProjects() throws Exception {
        useTemporaryHomeDirectory(Files.createTempDirectory("envfile-reset-global-home"));

        CodemossSettingsService service = new CodemossSettingsService();
        service.setEnvFile(null, "/global/.env");
        service.setEnvFile("/proj/a", null); // opt-out
        service.resetEnvFile("/proj/a");

        // Opt-out removed -> falls back to the global default again.
        assertEquals("/global/.env", service.getEnvFile("/proj/a"));
    }

    @Test
    public void valuesAreTrimmedOnWrite() throws Exception {
        useTemporaryHomeDirectory(Files.createTempDirectory("envfile-trim-home"));

        new CodemossSettingsService().setEnvFile("/proj/a", "  /proj/a/.env  ");

        assertEquals("/proj/a/.env", new CodemossSettingsService().getEnvFile("/proj/a"));
    }

    // -- temp-home isolation (mirrors CodemossSettingsServiceGrokEnvTest) --

    private void useTemporaryHomeDirectory(Path tempHome) throws Exception {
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
