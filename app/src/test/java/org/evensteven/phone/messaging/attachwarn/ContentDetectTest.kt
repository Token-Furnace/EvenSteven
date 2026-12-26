package org.evensteven.phone.messaging.attachwarn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContentDetectTest {

    @Test
    fun magicBytes_neverFilenameExtension() {
        assertEquals("image/jpeg", detectAttachmentType(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0)))
        assertEquals("image/png", detectAttachmentType(byteArrayOf(0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte(), 0x0D.toByte())))
        assertEquals("image/gif", "GIF89a".toByteArray().let(::detectAttachmentType))
        assertEquals("image/bmp", byteArrayOf(0x42.toByte(), 0x4D.toByte()).let(::detectAttachmentType))
        val webp = ByteArray(12) { 0 }.also { System.arraycopy("RIFF".toByteArray(), 0, it, 0, 4); System.arraycopy("WEBP".toByteArray(), 0, it, 8, 4) }
        assertEquals("image/webp", detectAttachmentType(webp))
        val wav = ByteArray(12) { 0 }.also { System.arraycopy("RIFF".toByteArray(), 0, it, 0, 4); System.arraycopy("WAVE".toByteArray(), 0, it, 8, 4) }
        assertEquals("audio/wav", detectAttachmentType(wav))
        assertEquals("audio/mpeg", detectAttachmentType("ID3".toByteArray() + ByteArray(100)))
        assertEquals("audio/mpeg", byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte()).let(::detectAttachmentType))
        assertEquals("audio/ogg", "OggS".toByteArray().let(::detectAttachmentType))
        assertEquals("audio/amr", "#!AMR".toByteArray().let(::detectAttachmentType))
        assertEquals("audio/flac", "fLaC".toByteArray().let(::detectAttachmentType))
        assertEquals("audio/midi", byteArrayOf(0x4D.toByte(), 0x54.toByte(), 0x68.toByte(), 0x64.toByte()).let(::detectAttachmentType))
        val m4a = ByteArray(16) { 0 }.also { System.arraycopy("ftyp".toByteArray(), 0, it, 4, 4); System.arraycopy("M4A ".toByteArray(), 0, it, 8, 4) }
        assertEquals("audio/mp4", detectAttachmentType(m4a))
        val mp4 = ByteArray(16) { 0 }.also { System.arraycopy("ftyp".toByteArray(), 0, it, 4, 4); System.arraycopy("isom".toByteArray(), 0, it, 8, 4) }
        assertEquals("video/mp4", detectAttachmentType(mp4))
        val gp = ByteArray(16) { 0 }.also { System.arraycopy("ftyp".toByteArray(), 0, it, 4, 4); System.arraycopy("3gp4".toByteArray(), 0, it, 8, 4) }
        assertEquals("video/3gpp", detectAttachmentType(gp))
        assertNull(detectAttachmentType(ByteArray(0)))
        assertNull(detectAttachmentType(ByteArray(8) { 0x00 }))
    }

    @Test
    fun canonicalSpellings_followPortTable() {
        assertEquals("audio/mpeg", canonicalType("audio/mp3"))
        assertEquals("audio/mpeg", canonicalType("audio/x-mpeg"))
        assertEquals("audio/wav", canonicalType("audio/x-wav"))
        assertEquals("video/3gpp", canonicalType("video/3gp"))
        assertEquals("image/jpeg", canonicalType("image/jpg"))
        assertEquals("audio/mp4", canonicalType("audio/m4a"))
    }
}
