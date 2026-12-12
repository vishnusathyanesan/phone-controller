package com.vishnu.phonecontroller

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LogicTest {
    @Test fun buildNumber() {
        assertEquals(12, Updater.buildNumber("build-12"))
        assertNull(Updater.buildNumber("v1.2"))
    }

    @Test fun parseRelease() {
        val json = JSONObject(
            """{"tag_name":"build-7","body":"x","assets":[
               {"name":"phonectl.py","browser_download_url":"https://e/p"},
               {"name":"phone-controller.apk","browser_download_url":"https://e/a.apk"}]}"""
        )
        val r = Updater.parseRelease(json)!!
        assertEquals(7, r.build)
        assertEquals("https://e/a.apk", r.apkUrl)
    }

    @Test fun times() {
        assertEquals("07:05", normalizeTime("7:5"))
        assertEquals("22:00", normalizeTime("22.00"))
        assertNull(normalizeTime("24:00"))
        assertNull(normalizeTime("abc"))
    }

    @Test fun uptime() {
        assertEquals("1d 2h 3m", formatUptime(86400 + 7200 + 180))
        assertEquals("5m", formatUptime(300))
    }

    @Test fun macs() {
        assertEquals("aa:bb:cc:dd:ee:0f", normalizeMac(" AA-BB-cc-DD-ee-0F "))
        assertNull(normalizeMac("aa:bb:cc"))
    }
}
