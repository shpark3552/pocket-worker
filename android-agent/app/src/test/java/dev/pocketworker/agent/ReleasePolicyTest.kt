package dev.pocketworker.agent

import dev.pocketworker.agent.core.update.ReleasePolicy
import org.junit.Assert.*
import org.junit.Test

class ReleasePolicyTest {
    @Test fun onlyAHigherVersionCodeIsAnUpdate() {
        assertTrue(ReleasePolicy.isNewer(42, 41))
        assertFalse(ReleasePolicy.isNewer(41, 41))
        assertFalse(ReleasePolicy.isNewer(40, 41))
        assertFalse(ReleasePolicy.isNewer(0, 41))
        assertFalse(ReleasePolicy.isNewer(42, 0))
    }

    @Test fun shortNameShowsTheBetaLabel() {
        assertEquals("beta.42", ReleasePolicy.shortName("0.1.0-beta.42"))
        assertEquals("beta.7", ReleasePolicy.shortName("0.1.0-beta.7"))
        assertEquals("1.2.3", ReleasePolicy.shortName("1.2.3"))
    }

    @Test fun apkFileNameStaysInsideTheUpdatesFolder() {
        assertEquals("pocket-worker-0.1.0-beta.42.apk", ReleasePolicy.apkFileName("0.1.0-beta.42"))
        assertEquals("pocket-worker-__x_y.apk", ReleasePolicy.apkFileName("../x/y"))
        assertFalse(ReleasePolicy.apkFileName("0.1.0 beta/42").contains("/"))
        assertFalse(ReleasePolicy.apkFileName("../x").contains(".."))
    }

    @Test fun onlyForkReleaseAssetsOnGitHubAreAccepted() {
        val good = "https://github.com/shpark3552/pocket-worker/releases/download/v0.1.0-beta.42/pocket-worker-0.1.0-beta.42.apk"
        assertTrue(ReleasePolicy.allowedUrl(good))
        assertFalse(ReleasePolicy.allowedUrl(good.replace("https://", "http://")))
        assertFalse(ReleasePolicy.allowedUrl("https://example.com/pocket-worker.apk"))
        assertFalse(ReleasePolicy.allowedUrl("https://github.com/shpark3552/pocket-worker/releases/download/../x.apk"))
        assertFalse(ReleasePolicy.allowedUrl(good + "?x=1"))
        assertFalse(ReleasePolicy.allowedUrl(good + " "))
    }

    @Test fun checksumMustBeAFullSha256WhenPresent() {
        assertTrue(ReleasePolicy.validSha256(""))
        assertTrue(ReleasePolicy.validSha256("86ea23e516683ce620ab9970b840d6170ba318be1afb77d660a1ecac9763a99a"))
        assertFalse(ReleasePolicy.validSha256("86ea23e5"))
        assertFalse(ReleasePolicy.validSha256("86EA23E516683CE620AB9970B840D6170BA318BE1AFB77D660A1ECAC9763A99A"))
    }
}
