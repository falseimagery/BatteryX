package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class UpdaterTest {
    @Test
    public void comparesSemanticVersionsCorrectly() {
        assertTrue(Updater.compareVersions("v4.3", "4.2.2") > 0);
        assertTrue(Updater.compareVersions("4.10", "4.2.9") > 0);
        assertTrue(Updater.compareVersions("4.2.3", "4.2.2") > 0);
        assertTrue(Updater.compareVersions("4.2.2", "4.2") > 0);
        assertEquals(0, Updater.compareVersions("v4.3", "4.3.0"));
        assertEquals(0, Updater.compareVersions("V4.2.2", "4.2.2"));
        assertTrue(Updater.compareVersions("4.2.1", "4.2.2") < 0);
        assertTrue(Updater.compareVersions("4.2.2-beta", "4.3") < 0);
        // Pre-release vs stable and +build metadata
        assertTrue(Updater.compareVersions("4.4", "4.4-beta1") > 0);
        assertTrue(Updater.compareVersions("4.4.0", "4.4-rc1") > 0);
        assertTrue(Updater.compareVersions("4.4-beta2", "4.4-beta1") > 0);
        assertEquals(0, Updater.compareVersions("4.4+build123", "4.4"));
        assertTrue(Updater.compareVersions("4.4-rc1+2026", "4.4") < 0);
        // Huge numeric parts saturate instead of overflowing 32-bit int
        assertTrue(Updater.compareVersions("3000000000", "4.3.1") > 0);
        assertTrue(Updater.compareVersions("999999999999.0", "4.4") > 0);
    }

    @Test
    public void enforcesHttpsGithubHostAllowlist() {
        assertTrue(Updater.isAllowedUrl("https://api.github.com/repos/falseimagery/BatteryX/releases/latest"));
        assertTrue(Updater.isAllowedUrl("https://github.com/falseimagery/BatteryX/releases/download/v4.3/BatteryX.apk"));
        assertTrue(Updater.isAllowedUrl("https://github.com:443/falseimagery/BatteryX/releases/download/v4.4/BatteryX.apk"));
        assertTrue(Updater.isAllowedUrl("https://objects.githubusercontent.com/github-production-release-asset/foo"));
        assertTrue(Updater.isAllowedUrl("https://release-assets.githubusercontent.com/bar"));
        // Reject HTTP downgrades, spoofing hosts, userinfo, non-443 ports, and arbitrary domains
        assertFalse(Updater.isAllowedUrl("http://github.com/falseimagery/BatteryX/releases/download/v4.3/BatteryX.apk"));
        assertFalse(Updater.isAllowedUrl("https://evil.com@github.com/BatteryX.apk"));
        assertFalse(Updater.isAllowedUrl("https://user:pass@github.com/BatteryX.apk"));
        assertFalse(Updater.isAllowedUrl("https://github.com:8443/BatteryX.apk"));
        assertFalse(Updater.isAllowedUrl("https://evil.com\\@github.com/BatteryX.apk"));
        assertFalse(Updater.isAllowedUrl("https://evilgithub.com/BatteryX.apk"));
        assertFalse(Updater.isAllowedUrl("https://github.com.evil.example/BatteryX.apk"));
        assertFalse(Updater.isAllowedUrl("https://example.com/BatteryX.apk"));
        assertFalse(Updater.isAllowedUrl(""));
        assertFalse(Updater.isAllowedUrl(null));
    }

    @Test
    public void summarizesReleaseNotesCleanly() {
        String raw = "## BatteryX v4.3\n\n"
                + "### Highlights\n"
                + "- **In-app updater:** Tap `Check for updates` in Settings.\n"
                + "- SHA-256 verification.\n\n"
                + "### Install\n"
                + "1. Download BatteryX.apk below.\n";
        String out = Updater.summarizeNotes(raw);
        assertTrue(out.contains("Highlights"));
        assertTrue(out.contains("• In-app updater: Tap Check for updates in Settings."));
        assertTrue(out.contains("• SHA-256 verification."));
        assertFalse(out.contains("Download BatteryX.apk"));
        assertFalse(out.contains("**"));
        assertFalse(out.contains("`"));
    }
}
