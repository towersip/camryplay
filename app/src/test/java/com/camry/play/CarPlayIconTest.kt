package com.camry.play

import com.camry.play.carplay.Identity
import com.camry.play.carplay.Info
import com.camry.play.carplay.Plist
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CarPlayIconTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun onlyRendersOncePerVersionAndRecoversFromDamagedCache() {
        val file = File(tmp.root, "icon")
        var renders = 0
        fun read(version: Int) = cachedIcon(file, version) { byteArrayOf((++renders).toByte()) }
        assertArrayEquals(byteArrayOf(1), read(1))
        assertArrayEquals(byteArrayOf(1), read(1))
        assertArrayEquals(byteArrayOf(2), read(2))
        file.writeBytes(file.readBytes().also { it[8] = 0 })
        assertArrayEquals(byteArrayOf(3), read(2))
        file.writeBytes(file.readBytes().take(6).toByteArray())
        assertArrayEquals(byteArrayOf(4), read(2))
        assertEquals(4, renders)
    }

    @Test fun missingOrUnwritableCacheDoesNotPreventReturningAnIcon() {
        val file = File(tmp.newFile(), "not-a-directory")
        val png = byteArrayOf(1, 2, 3)
        assertSame(png, cachedIcon(file, 1) { png })
        assertNull(cachedIcon(file, 1) { null })
    }

    @Test fun buildingConfigurationDoesNotWaitForTheIconButInfoIncludesIt() {
        var renders = 0
        val png = byteArrayOf(1, 2, 3)
        val deferred = lazy { renders++; png }
        val c = Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, 250, 60,
            null, "Toyota", deferredIcon = deferred)
        assertEquals(0, renders)
        val id = Identity(ByteArray(32), ByteArray(64), "test")
        repeat(2) {
            val decoded = Plist.decode(Info.build(c, id)) as Map<*, *>
            val icon = (decoded["oemIcons"] as List<*>).single() as Map<*, *>
            assertArrayEquals(png, icon["imageData"] as ByteArray)
        }
        assertEquals(1, renders)
    }
}
