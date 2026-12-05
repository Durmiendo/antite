package dev.antite.keys

import java.io.File

class SealedFile(private val disk: Disk, private val file: File, private val aad: ByteArray) {
    fun read(key: CoreKey): ByteArray = Ciphers.unbox(key, disk.readAll(file), aad)

    fun write(key: CoreKey, cipher: Cipher256, plain: ByteArray) {
        disk.mkdirs(file.parentFile)
        disk.replace(file, Ciphers.box(cipher, key, plain, aad))
    }

    fun recrypt(key: CoreKey, cipher: Cipher256) {
        val boxed = disk.readAll(file)
        if (Ciphers.boxCipher(boxed) != cipher) write(key, cipher, Ciphers.unbox(key, boxed, aad))
    }
}
