package com.camry.play

import com.camry.play.carplay.Crypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

/**
 * 转接层对着电脑自带的同接口加密库跑公开标准里的测试数据（RFC 7539、7748、8032、5869）。
 * 期望值另外用别的实现算过一遍，是一致的。电脑上没有这个库时跳过。
 */
class CryptoTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private val hostLib = HostNative.cryptoLib

    private fun native() {
        val jni = System.getProperty("camry.jni")
        assumeTrue("没有电脑版的转接层", jni != null && File(jni).exists())
        assumeTrue("电脑上没有同接口的加密库：${Crypto.load(null, jni, hostLib)}", Crypto.load(null, jni, hostLib) == null)
    }

    private val key = ByteArray(32) { (0x80 + it).toByte() }
    private val nonce = hex("070000004041424344454647")
    private val ad = hex("50515253c0c1c2c3c4c5c6c7")
    private val text = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it."
    private val sealed = hex(
        "d31a8d34648e60db7b86afbc53ef7ec2a4aded51296e08fea9e2b5a736ee62d63dbea45e8ca9671282fafb69da92728b1a71de0a9e060b29" +
            "05d6a5b67ecd3b3692ddbd7f2d778b8c9803aee328091b58fab324e4fad675945585808b4831d7bc3ff4def08e4b7a9de576d26586cec64b61" +
            "161ae10b594f09e26a7e902ecbd0600691",
    )

    @Before
    fun reset() = Unit

    @Test
    fun hkdfMatchesReference() {
        assertEquals(
            "faf9f3558a8ed1e45219bd94fb6d27e5b43a1bc861157fc2a0d291d8e3df410a50891da5d6730734836ff9391b671ae4faf1635c2005250f6f" +
                "b03a7659af9abdb1fc6960037b9e8b",
            Crypto.hkdf(ByteArray(32) { it.toByte() }, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info", 72).hex(),
        )
        assertEquals(
            "f5fa02b18298a72a8c23898a8703472c6eb179dc204c03425c970e3b164bf90f",
            Crypto.hkdf(ByteArray(22) { 0x0b }, ByteArray(0), ByteArray(0), 32).hex(),
        )
    }

    @Test
    fun aeadSealsAndOpensInPlace() {
        native()
        val ctx = Crypto.aeadNew(key)
        assertTrue(ctx != 0L)
        // 前面留 5 字节、后面留 3 字节，确认只动中间那一段
        val buf = ByteArray(5 + text.length + Crypto.TAG + 3) { 0x55 }
        System.arraycopy(text.toByteArray(), 0, buf, 5, text.length)
        assertEquals(sealed.size, Crypto.seal(ctx, nonce, ad, 0, ad.size, buf, 5, text.length))
        assertArrayEquals(sealed, buf.copyOfRange(5, 5 + sealed.size))
        assertTrue(buf.take(5).all { it == 0x55.toByte() } && buf.takeLast(3).all { it == 0x55.toByte() })
        assertEquals(text.length, Crypto.open(ctx, nonce, ad, 0, ad.size, buf, 5, sealed.size))
        assertEquals(text, String(buf, 5, text.length))

        // 附加数据带偏移
        val padded = ByteArray(2) + ad + ByteArray(2)
        val again = sealed.clone()
        assertEquals(text.length, Crypto.open(ctx, nonce, padded, 2, ad.size, again, 0, again.size))

        // 改一个字节、换附加数据、换 nonce：都要失败，而且内容不变
        val bad = sealed.clone().also { it[10] = (it[10] + 1).toByte() }
        val before = bad.clone()
        assertEquals(-1, Crypto.open(ctx, nonce, ad, 0, ad.size, bad, 0, bad.size))
        assertArrayEquals(before, bad)
        assertEquals(-1, Crypto.open(ctx, nonce, null, 0, 0, sealed.clone(), 0, sealed.size))
        assertEquals(-1, Crypto.open(ctx, hex("080000004041424344454647"), ad, 0, ad.size, sealed.clone(), 0, sealed.size))

        // 越界和长度不对的参数：返回 -1，不崩
        assertEquals(-1, Crypto.seal(ctx, nonce, null, 0, 0, ByteArray(20), 0, 5 + 1))            // 后面留不够 16 字节
        assertEquals(-1, Crypto.seal(ctx, nonce, null, 0, 0, ByteArray(20), -1, 2))
        assertEquals(-1, Crypto.open(ctx, nonce, null, 0, 0, ByteArray(20), 10, 11))
        assertEquals(-1, Crypto.open(ctx, nonce, null, 0, 0, ByteArray(20), 0, 15))               // 比校验还短
        assertEquals(-1, Crypto.open(ctx, ByteArray(8), null, 0, 0, sealed.clone(), 0, sealed.size))
        assertEquals(-1, Crypto.open(ctx, nonce, ad, 6, 12, sealed.clone(), 0, sealed.size))
        assertEquals(-1, Crypto.open(ctx, nonce, ByteArray(100), 0, 100, sealed.clone(), 0, sealed.size))
        assertEquals(-1, Crypto.open(0, nonce, ad, 0, ad.size, sealed.clone(), 0, sealed.size))
        assertEquals(0L, Crypto.aeadNew(ByteArray(16)))

        // 直接缓冲区
        val direct = ByteBuffer.allocateDirect(sealed.size + 7)
        direct.position(7)
        direct.put(sealed)
        assertEquals(text.length, Crypto.openDirect(ctx, nonce, ad, 0, ad.size, direct, 7, sealed.size))
        val plain = ByteArray(text.length)
        direct.position(7)
        direct.get(plain)
        assertEquals(text, String(plain))
        assertEquals(-1, Crypto.openDirect(ctx, nonce, ad, 0, ad.size, direct, 8, sealed.size))
        assertEquals(-1, Crypto.openDirect(ctx, nonce, ad, 0, ad.size, ByteBuffer.allocate(64), 0, 32))   // 不是直接缓冲区
        Crypto.aeadFree(ctx)
        Crypto.aeadFree(0)
    }

    @Test
    fun x25519MatchesRfc7748() {
        native()
        val alice = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val bobPub = hex("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", Crypto.x25519Public(alice).hex())
        val shared = ByteArray(32)
        assertTrue(Crypto.x25519(shared, alice, bobPub))
        assertEquals("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742", shared.hex())
        assertFalse(Crypto.x25519(shared, alice, ByteArray(31)))
        assertFalse(Crypto.x25519(shared, alice, ByteArray(32)))   // 全 0 的公钥：结果没有意义，库会拒绝
    }

    @Test
    fun ed25519MatchesRfc8032() {
        native()
        val seed = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        val pub = ByteArray(32)
        val priv = ByteArray(64)
        assertTrue(Crypto.edKeypair(seed, pub, priv))
        assertEquals("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", pub.hex())
        assertArrayEquals(seed + pub, priv)
        val sig = ByteArray(64)
        assertTrue(Crypto.edSign(ByteArray(0), priv, sig))
        assertEquals(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe2465" +
                "5141438e7a100b",
            sig.hex(),
        )
        assertTrue(Crypto.edSign("abc".toByteArray(), priv, sig))
        assertEquals(
            "80d724b01e7ca260f4cc7f8de7c95f73cfac615bab1f762b6435b6ec26c8cf6d2c758dae2f87399a8eeda1cbcd2835ac5ba66d6ecaa3aba5e5" +
                "67a751053dc207",
            sig.hex(),
        )
        assertTrue(Crypto.edVerify("abc".toByteArray(), sig, pub))
        assertFalse(Crypto.edVerify("abd".toByteArray(), sig, pub))
        assertFalse(Crypto.edVerify("abc".toByteArray(), sig.clone().also { it[0] = (it[0] + 1).toByte() }, pub))
        assertFalse(Crypto.edSign("abc".toByteArray(), ByteArray(32), sig))
    }

    @Test
    fun selfTestPassesOnThisLibrary() {
        native()
        assertNull(Crypto.selfTest())
    }
}
