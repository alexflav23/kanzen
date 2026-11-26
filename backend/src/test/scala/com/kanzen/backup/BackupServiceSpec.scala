package com.kanzen.backup

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

/** F30 / #6 unit tests: manifest, SHA-256 checksums, schema evolution compatibility, and AES-256-GCM envelope
  * encryption.
  */
class BackupServiceSpec extends AnyFreeSpec with Matchers {
  "BackupService & BackupCrypto (#6)" - {
    "produces a deterministic checksum" in {
      BackupService.checksum("a=1,b=2") shouldBe BackupService.checksum("a=1,b=2")
      BackupService.checksum("a=1") should not be BackupService.checksum("a=2")
    }
    "builds a manifest with version + counts + checksum" in {
      val m = BackupService.manifest(Map("assets" -> 1240L, "documents" -> 842L))
      m.hcursor.get[String]("export_version").toOption shouldBe Some(BackupService.exportVersion)
      m.hcursor.downField("object_counts").get[Long]("assets").toOption shouldBe Some(1240L)
      m.hcursor.get[String]("counts_checksum").toOption.exists(_.nonEmpty) shouldBe true
    }
    "restore is compatible only into same-or-newer schema" in {
      BackupService.restoreCompatible("2026-05", "2026-11") shouldBe true
      BackupService.restoreCompatible("2026-11", "2026-11") shouldBe true
      BackupService.restoreCompatible("2027-01", "2026-11") shouldBe false
    }
    "AES-256-GCM encrypts, authenticates manifest AAD, and rejects wrong passphrases or tampered ciphertext" in {
      val manifestSum = BackupService.checksum("""{"export_version":"2.0.0"}""")
      val sealedPayload = BackupCrypto.encrypt("""{"data":{"assets":[]}}""", "vault-passphrase-123", manifestSum)
      BackupCrypto.decrypt(sealedPayload, "vault-passphrase-123", manifestSum) shouldBe Right(
        """{"data":{"assets":[]}}"""
      )
      BackupCrypto.decrypt(sealedPayload, "wrong-passphrase", manifestSum).isLeft shouldBe true
      BackupCrypto.decrypt(sealedPayload, "vault-passphrase-123", "tampered-manifest-sum").isLeft shouldBe true
      val flipped = sealedPayload.copy(ciphertextB64 = "AAAA" + sealedPayload.ciphertextB64.drop(4))
      BackupCrypto.decrypt(flipped, "vault-passphrase-123", manifestSum).isLeft shouldBe true
    }
  }
}
