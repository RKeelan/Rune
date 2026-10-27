package com.rkeelan.rune

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.xmlpull.v1.XmlPullParser
import java.io.File

/**
 * What the manifest promises the sign-in: the redirect reaches the activity, Graph can be reached over HTTPS, and plain HTTP only
 * by the dev flavour, to the fake Graph server, and nothing is backed up.
 */
@RunWith(RobolectricTestRunner::class)
class ManifestTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun activitiesFor(uri: String): List<String> {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(context.packageName)
        return context.packageManager.queryIntentActivities(intent, 0).map { it.activityInfo.name }
    }

    @Test
    fun `the sign-in's redirect, and only it, reaches the main activity from a browser`() {
        assertEquals(listOf(MainActivity::class.java.name), activitiesFor("$REDIRECT?code=c&state=s"))
        // As Microsoft sends it, with a '/' after the host.
        assertEquals(listOf(MainActivity::class.java.name), activitiesFor("$REDIRECT/?code=c&state=s"))
        assertEquals(emptyList<String>(), activitiesFor("${BuildConfig.APPLICATION_ID}://other?code=c&state=s"))
        assertEquals(emptyList<String>(), activitiesFor("https://auth?code=c&state=s"))
    }

    @Test
    fun `the app may reach the network`() {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        assertTrue(info.requestedPermissions.orEmpty().contains(android.Manifest.permission.INTERNET))
    }

    @Test
    fun `nothing is backed up or transferred, from any domain`() {
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        val excluded = HashMap<String, MutableSet<String>>()
        val parser = context.resources.getXml(R.xml.data_extraction_rules)
        var section: String? = null
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG) continue
            when (parser.name) {
                "cloud-backup", "device-transfer" -> section = parser.name

                "exclude" -> {
                    assertEquals("the whole domain", ".", parser.getAttributeValue(null, "path"))
                    excluded.getOrPut(section!!) { HashSet() } += parser.getAttributeValue(null, "domain")
                }

                "data-extraction-rules" -> Unit

                else -> throw AssertionError("Unexpected <${parser.name}>, which could include something")
            }
        }
        val every = setOf(
            "root", "file", "database", "sharedpref", "external", "device_root", "device_file", "device_database", "device_sharedpref",
        )
        assertEquals(mapOf("cloud-backup" to every, "device-transfer" to every), excluded)
    }

    @Test
    fun `the dev flavour may speak plain HTTP to 10_0_2_2 alone`() {
        assertTrue(File("src/dev/AndroidManifest.xml").readText().contains("android:networkSecurityConfig=\"@xml/network_security_config\""))
        val parser = context.resources.getXml(R.xml.network_security_config)
        val seen = ArrayList<String>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> seen += when (parser.name) {
                    "network-security-config" -> "config"
                    "base-config", "domain-config" -> "${parser.name} cleartext=${parser.getAttributeValue(null, "cleartextTrafficPermitted")}"
                    "domain" -> "domain subdomains=${parser.getAttributeValue(null, "includeSubdomains")}"
                    else -> throw AssertionError("Unexpected <${parser.name}>")
                }

                XmlPullParser.TEXT -> if (parser.text.isNotBlank()) seen += parser.text.trim()
            }
        }
        assertEquals(listOf("config", "base-config cleartext=false", "domain-config cleartext=true", "domain subdomains=false", "10.0.2.2"), seen)
    }

    @Test
    fun `every other flavour and build type speaks HTTPS alone, and never to the local network`() {
        // Since Android 9, an app with no network security config allowing it cannot speak plain HTTP.
        assertTrue(context.applicationInfo.targetSdkVersion >= Build.VERSION_CODES.P)
        val sets = File("src").listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith("dev") && !it.name.startsWith("test") }
        assertTrue(sets.any { it.name == "main" })
        for (set in sets) {
            val manifest = File(set, "AndroidManifest.xml").takeIf { it.exists() }?.readText().orEmpty()
            for (forbidden in listOf("networkSecurityConfig", "usesCleartextTraffic", "ACCESS_LOCAL_NETWORK")) {
                assertFalse("${set.name} has $forbidden", manifest.contains(forbidden))
            }
            assertFalse(set.name, File(set, "res/xml/network_security_config.xml").exists())
        }
    }
}
