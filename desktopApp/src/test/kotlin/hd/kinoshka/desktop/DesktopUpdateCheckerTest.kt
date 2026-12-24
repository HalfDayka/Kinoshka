package hd.kinoshka.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopUpdateCheckerTest {

    @Test
    fun `stable release object maps msi asset and metadata`() {
        val json = """
            {
              "tag_name": "v1.2.1",
              "name": "Kinoshka 1.2.1",
              "html_url": "https://github.com/HalfDayka/Kinoshka/releases/tag/v1.2.1",
              "body": "Что нового в 1.2.1",
              "prerelease": false,
              "draft": false,
              "assets": [
                {
                  "name": "kinoshka-v1.2.1.apk",
                  "browser_download_url": "https://example.test/kinoshka-v1.2.1.apk",
                  "size": 123456,
                  "content_type": "application/vnd.android.package-archive",
                  "digest": "sha256:apkdigest"
                },
                {
                  "name": "Kinoshka-1.2.1.msi",
                  "browser_download_url": "https://example.test/Kinoshka-1.2.1.msi",
                  "size": 789012,
                  "content_type": "application/x-msi",
                  "digest": "sha256:eedc1234"
                }
              ]
            }
        """.trimIndent()

        val result = DesktopUpdateChecker.selectGitHubRelease(
            json = json,
            beta = false,
            currentVersion = "1.1.11-beta.25",
        )

        assertTrue(result is GitHubReleaseLookup.Update)
        val release = (result as GitHubReleaseLookup.Update).release
        assertEquals("1.2.1", release.versionName)
        assertEquals("https://example.test/Kinoshka-1.2.1.msi", release.msiUrl)
        assertEquals("https://github.com/HalfDayka/Kinoshka/releases/tag/v1.2.1", release.pageUrl)
        assertEquals("Что нового в 1.2.1", release.changelog)
        assertEquals("eedc1234", release.sha256)
        assertEquals(789012L, release.sizeBytes)
        assertFalse(release.prerelease)
    }

    @Test
    fun `stable selection rejects prerelease`() {
        val json = """
            {
              "tag_name": "v1.2.2-beta.1",
              "html_url": "https://github.com/HalfDayka/Kinoshka/releases/tag/v1.2.2-beta.1",
              "body": "beta",
              "prerelease": true,
              "draft": false,
              "assets": [
                {
                  "name": "Kinoshka-1.2.2-beta.1.msi",
                  "browser_download_url": "https://example.test/Kinoshka-1.2.2-beta.1.msi",
                  "size": 10,
                  "digest": "sha256:aa"
                }
              ]
            }
        """.trimIndent()

        val result = DesktopUpdateChecker.selectGitHubRelease(
            json = json,
            beta = false,
            currentVersion = "1.1.11-beta.25",
        )

        assertTrue(result is GitHubReleaseLookup.Fallback)
    }

    @Test
    fun `stable selection falls back when release has no msi asset`() {
        val json = """
            {
              "tag_name": "v1.2.1",
              "html_url": "https://github.com/HalfDayka/Kinoshka/releases/tag/v1.2.1",
              "body": "",
              "prerelease": false,
              "draft": false,
              "assets": [
                {
                  "name": "kinoshka-v1.2.1.apk",
                  "browser_download_url": "https://example.test/kinoshka-v1.2.1.apk",
                  "size": 123456,
                  "digest": "sha256:apkdigest"
                }
              ]
            }
        """.trimIndent()

        val result = DesktopUpdateChecker.selectGitHubRelease(
            json = json,
            beta = false,
            currentVersion = "1.1.11-beta.25",
        )

        assertTrue(result is GitHubReleaseLookup.Fallback)
    }

    @Test
    fun `stable selection reports up to date when release is not newer`() {
        val json = """
            {
              "tag_name": "v1.1.11-beta.25",
              "prerelease": false,
              "draft": false,
              "assets": [
                {
                  "name": "Kinoshka-1.1.11-beta.25.msi",
                  "browser_download_url": "https://example.test/Kinoshka.msi",
                  "size": 10
                }
              ]
            }
        """.trimIndent()

        val result = DesktopUpdateChecker.selectGitHubRelease(
            json = json,
            beta = false,
            currentVersion = "1.1.11-beta.25",
        )

        assertEquals(GitHubReleaseLookup.UpToDate, result)
    }

    @Test
    fun `beta list selects newest installable release including prerelease`() {
        val json = """
            [
              {
                "tag_name": "v1.2.0",
                "html_url": "https://example.test/v1.2.0",
                "body": "stable",
                "prerelease": false,
                "draft": false,
                "assets": [
                  {
                    "name": "Kinoshka-1.2.0.msi",
                    "browser_download_url": "https://example.test/Kinoshka-1.2.0.msi",
                    "size": 100,
                    "digest": "sha256:stable"
                  }
                ]
              },
              {
                "tag_name": "v1.2.1-beta.42",
                "html_url": "https://example.test/v1.2.1-beta.42",
                "body": "beta",
                "prerelease": true,
                "draft": false,
                "assets": [
                  {
                    "name": "kinoshka-v1.2.1-beta.42.apk",
                    "browser_download_url": "https://example.test/app.apk",
                    "size": 50
                  },
                  {
                    "name": "Kinoshka-1.2.1-beta.42.msi",
                    "browser_download_url": "https://example.test/Kinoshka-1.2.1-beta.42.msi",
                    "size": 200,
                    "digest": "sha256:beta"
                  }
                ]
              }
            ]
        """.trimIndent()

        val result = DesktopUpdateChecker.selectGitHubRelease(
            json = json,
            beta = true,
            currentVersion = "1.1.11-beta.25",
        )

        assertTrue(result is GitHubReleaseLookup.Update)
        val release = (result as GitHubReleaseLookup.Update).release
        assertEquals("1.2.1-beta.42", release.versionName)
        assertEquals("https://example.test/Kinoshka-1.2.1-beta.42.msi", release.msiUrl)
        assertEquals("https://example.test/v1.2.1-beta.42", release.pageUrl)
        assertEquals("beta", release.changelog)
        assertEquals("beta", release.sha256)
        assertEquals(200L, release.sizeBytes)
        assertTrue(release.prerelease)
    }

    @Test
    fun `beta selection ignores draft releases`() {
        val json = """
            [
              {
                "tag_name": "v9.9.9",
                "prerelease": false,
                "draft": true,
                "assets": [
                  {
                    "name": "Kinoshka-9.9.9.msi",
                    "browser_download_url": "https://example.test/Kinoshka-9.9.9.msi",
                    "size": 999,
                    "digest": "sha256:draft"
                  }
                ]
              },
              {
                "tag_name": "v1.2.1-beta.42",
                "prerelease": true,
                "draft": false,
                "assets": [
                  {
                    "name": "Kinoshka-1.2.1-beta.42.msi",
                    "browser_download_url": "https://example.test/Kinoshka-1.2.1-beta.42.msi",
                    "size": 200
                  }
                ]
              }
            ]
        """.trimIndent()

        val result = DesktopUpdateChecker.selectGitHubRelease(
            json = json,
            beta = true,
            currentVersion = "1.1.11-beta.25",
        )

        assertTrue(result is GitHubReleaseLookup.Update)
        val release = (result as GitHubReleaseLookup.Update).release
        assertEquals("1.2.1-beta.42", release.versionName)
        assertNull(release.sha256)
    }

    @Test
    fun `beta selection skips newest release without msi and picks older installable release`() {
        val json = """
            [
              {
                "tag_name": "v1.2.2-beta.1",
                "prerelease": true,
                "draft": false,
                "assets": [
                  {
                    "name": "kinoshka-v1.2.2-beta.1.apk",
                    "browser_download_url": "https://example.test/kinoshka-v1.2.2-beta.1.apk",
                    "size": 120
                  }
                ]
              },
              {
                "tag_name": "v1.2.1-beta.42",
                "prerelease": true,
                "draft": false,
                "assets": [
                  {
                    "name": "Kinoshka-1.2.1-beta.42.msi",
                    "browser_download_url": "https://example.test/Kinoshka-1.2.1-beta.42.msi",
                    "size": 200
                  }
                ]
              }
            ]
        """.trimIndent()

        val result = DesktopUpdateChecker.selectGitHubRelease(
            json = json,
            beta = true,
            currentVersion = "1.1.11-beta.25",
        )

        assertTrue(result is GitHubReleaseLookup.Update)
        val release = (result as GitHubReleaseLookup.Update).release
        assertEquals("1.2.1-beta.42", release.versionName)
    }

    @Test
    fun `beta selection reports up to date when newest installable is current or older`() {
        val json = """
            [
              {
                "tag_name": "v1.1.11-beta.25",
                "prerelease": true,
                "draft": false,
                "assets": [
                  {
                    "name": "Kinoshka-1.1.11-beta.25.msi",
                    "browser_download_url": "https://example.test/Kinoshka-1.1.11-beta.25.msi",
                    "size": 10
                  }
                ]
              },
              {
                "tag_name": "v1.1.10",
                "prerelease": false,
                "draft": false,
                "assets": [
                  {
                    "name": "Kinoshka-1.1.10.msi",
                    "browser_download_url": "https://example.test/Kinoshka-1.1.10.msi",
                    "size": 10
                  }
                ]
              }
            ]
        """.trimIndent()

        assertEquals(
            GitHubReleaseLookup.UpToDate,
            DesktopUpdateChecker.selectGitHubRelease(
                json = json,
                beta = true,
                currentVersion = "1.1.11-beta.25",
            ),
        )
        assertEquals(
            GitHubReleaseLookup.UpToDate,
            DesktopUpdateChecker.selectGitHubRelease(
                json = json,
                beta = true,
                currentVersion = "1.2.0",
            ),
        )
    }

    @Test
    fun `missing or non-sha256 digest yields null sha256`() {
        val json = """
            {
              "tag_name": "v1.2.3",
              "html_url": "https://example.test/v1.2.3",
              "body": "",
              "prerelease": false,
              "draft": false,
              "assets": [
                {
                  "name": "kinoshka-v1.2.3.apk",
                  "browser_download_url": "https://example.test/kinoshka-v1.2.3.apk",
                  "size": 100,
                  "digest": "sha256:apkdigest"
                },
                {
                  "name": "Kinoshka-1.2.3.msi",
                  "browser_download_url": "https://example.test/Kinoshka-1.2.3.msi",
                  "size": 300
                }
              ]
            }
        """.trimIndent()

        val missingDigest = DesktopUpdateChecker.selectGitHubRelease(
            json = json,
            beta = false,
            currentVersion = "1.1.11-beta.25",
        )
        assertTrue(missingDigest is GitHubReleaseLookup.Update)
        val release = (missingDigest as GitHubReleaseLookup.Update).release
        assertNull(release.sha256)
        assertEquals("Kinoshka-1.2.3.msi", release.msiUrl.substringAfterLast('/'))

        val nonSha256 = DesktopUpdateChecker.selectGitHubRelease(
            json = json.replace("\"size\": 300", "\"size\": 300, \"digest\": \"md5:1234\""),
            beta = false,
            currentVersion = "1.1.11-beta.25",
        )
        assertTrue(nonSha256 is GitHubReleaseLookup.Update)
        assertNull((nonSha256 as GitHubReleaseLookup.Update).release.sha256)
    }

    @Test
    fun `repository parser accepts releases url variants`() {
        assertEquals(
            "HalfDayka" to "Kinoshka",
            DesktopUpdateChecker.parseGitHubRepository("https://github.com/HalfDayka/Kinoshka/releases"),
        )
        assertEquals(
            "HalfDayka" to "Kinoshka",
            DesktopUpdateChecker.parseGitHubRepository("https://github.com/HalfDayka/Kinoshka/"),
        )
        assertEquals(
            "HalfDayka" to "Kinoshka",
            DesktopUpdateChecker.parseGitHubRepository("https://api.github.com/repos/HalfDayka/Kinoshka/releases/latest"),
        )
        assertNull(DesktopUpdateChecker.parseGitHubRepository("https://example.test/HalfDayka/Kinoshka/releases"))
    }
}
