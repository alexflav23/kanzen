package com.kanzen.backup

import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.{Cipher, SecretKeyFactory}
import javax.crypto.spec.{GCMParameterSpec, PBEKeySpec, SecretKeySpec}
import scala.util.Try

/** Issue #6 — Authenticated envelope encryption (`AES-256-GCM+PBKDF2-HMAC-SHA256`) for tenant backup archives.
  *   - Derives a 256-bit AES key from the passphrase + 16-byte random salt using PBKDF2-HMAC-SHA256 (210,000
  *     iterations).
  *   - Encrypts the canonical JSON payload (`{ data, blobs }`) with a 96-bit random IV and 128-bit GCM authentication
  *     tag, binding `manifestChecksum` as Additional Authenticated Data (AAD) so swapping the outer manifest fails
  *     authentication immediately.
  */
object BackupCrypto {
  val Algorithm = "AES-256-GCM+PBKDF2-HMAC-SHA256"
  val DefaultIterations = 210000
  private val KeyBits = 256
  private val TagBits = 128
  private val SaltBytes = 16
  private val IvBytes = 12
  private val rng = new SecureRandom()

  final case class SealedPayload(
      algorithm: String,
      kdfIterations: Int,
      saltB64: String,
      ivB64: String,
      ciphertextB64: String,
      manifestChecksum: String
  )

  private def deriveKey(passphrase: String, salt: Array[Byte], iterations: Int): SecretKeySpec = {
    val spec = new PBEKeySpec(passphrase.toCharArray, salt, iterations, KeyBits)
    try {
      val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
      new SecretKeySpec(skf.generateSecret(spec).getEncoded, "AES")
    } finally {
      spec.clearPassword()
    }
  }

  def encrypt(plaintextUtf8: String, passphrase: String, manifestChecksum: String): SealedPayload = {
    val salt = new Array[Byte](SaltBytes)
    val iv = new Array[Byte](IvBytes)
    rng.nextBytes(salt)
    rng.nextBytes(iv)

    val key = deriveKey(passphrase, salt, DefaultIterations)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TagBits, iv))
    cipher.updateAAD(manifestChecksum.getBytes(StandardCharsets.UTF_8))
    val ct = cipher.doFinal(plaintextUtf8.getBytes(StandardCharsets.UTF_8))

    val b64 = Base64.getEncoder
    SealedPayload(
      algorithm = Algorithm,
      kdfIterations = DefaultIterations,
      saltB64 = b64.encodeToString(salt),
      ivB64 = b64.encodeToString(iv),
      ciphertextB64 = b64.encodeToString(ct),
      manifestChecksum = manifestChecksum
    )
  }

  def decrypt(
      sealedPayload: SealedPayload,
      passphrase: String,
      expectedManifestChecksum: String
  ): Either[String, String] =
    if (sealedPayload.algorithm != Algorithm)
      Left(s"unsupported encryption algorithm '${sealedPayload.algorithm}'")
    else if (sealedPayload.manifestChecksum != expectedManifestChecksum)
      Left("encrypted envelope manifest checksum mismatch (archive header tampered)")
    else
      Try {
        val b64 = Base64.getDecoder
        val salt = b64.decode(sealedPayload.saltB64)
        val iv = b64.decode(sealedPayload.ivB64)
        val ct = b64.decode(sealedPayload.ciphertextB64)
        val key = deriveKey(passphrase, salt, sealedPayload.kdfIterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TagBits, iv))
        cipher.updateAAD(expectedManifestChecksum.getBytes(StandardCharsets.UTF_8))
        new String(cipher.doFinal(ct), StandardCharsets.UTF_8)
      }.toEither.left.map(_ => "decryption failed (wrong passphrase or corrupted ciphertext/authentication tag)")
}
