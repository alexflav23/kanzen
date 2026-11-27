package com.kanzen.identity

import cats.effect.IO
import com.kanzen.api.{Me, Tenants, WorkspaceUsers}
import com.kanzen.auth.{Auth, DevAuth, JwtVerifier}
import com.kanzen.db.TestDb
import com.kanzen.mail.StubMailer
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import sttp.model.StatusCode
import weaver.IOSuite

import java.util.UUID

/** F01 / F46 / #11 — Multi-login Cognito/federated identity linking, lockout & cross-account hijack protection,
  * workspace user invitations, and invited-user activation + multi-provider login setup.
  */
object MultiLoginAndOnboardingIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  test(
    "JwtVerifier and Auth parse direct Google/Apple OIDC tokens (accounts.google.com) and Cognito federated tokens accurately"
  ) { xa =>
    for {
      dev <- DevAuth.generate("https://cognito-idp.eu-west-1.amazonaws.com/pool-multi", "web-client")
      directGoogleDev <- DevAuth.generate("https://accounts.google.com", "999888-direct.apps.googleusercontent.com")
      gTok = dev.mint("founder.personal@gmail.com", "principal", provider = Some("Google"), providerSub = Some("g-123"))
      directGoogleTok = directGoogleDev.mint("direct.user@gmail.com", "staff", providerSub = Some("google-sub-777"))
      aTok = dev.mint(
        "relay99@privaterelay.appleid.com",
        "principal",
        provider = Some("SignInWithApple"),
        providerSub = Some("apple-999")
      )
      oTok = dev.mint("sso@enterprise.example", "manager", provider = Some("oidc:Okta"), providerSub = Some("okta-42"))
      sTok = dev.mint("ad@enterprise.example", "staff", provider = Some("saml:AzureAD"), providerSub = Some("az-7"))

      cg <- JwtVerifier.verify(gTok, dev.jwks, "https://cognito-idp.eu-west-1.amazonaws.com/pool-multi", "web-client")
      authWithDynamicGoogle = Auth(
        directGoogleDev.jwks,
        "https://cognito-idp.eu-west-1.amazonaws.com/pool-multi,https://accounts.google.com",
        "web-client",
        Principals.resolver(xa),
        extraAudiences = IO.pure(List("999888-direct.apps.googleusercontent.com"))
      )
      cdg <- authWithDynamicGoogle.verifyToken(directGoogleTok)
      ca <- JwtVerifier.verify(aTok, dev.jwks, "https://cognito-idp.eu-west-1.amazonaws.com/pool-multi", "web-client")
      co <- JwtVerifier.verify(oTok, dev.jwks, "https://cognito-idp.eu-west-1.amazonaws.com/pool-multi", "web-client")
      cs <- JwtVerifier.verify(sTok, dev.jwks, "https://cognito-idp.eu-west-1.amazonaws.com/pool-multi", "web-client")
    } yield expect(cg.exists(c => c.provider == "google" && c.providerSubject.contains("g-123"))) and
      expect(
        cdg.exists(c =>
          c.provider == "google" && c.providerSubject.contains("google-sub-777") && c.email == "direct.user@gmail.com"
        )
      ) and
      expect(ca.exists(c => c.provider == "apple" && c.providerSubject.contains("apple-999"))) and
      expect(co.exists(c => c.provider == "oidc:okta" && c.providerSubject.contains("okta-42"))) and
      expect(cs.exists(c => c.provider == "saml:azuread" && c.providerSubject.contains("az-7")))
  }

  test(
    "a user can link Google, Apple (private-relay email), and OIDC logins to one account, sign in with any of them, and cannot unlink their last login"
  ) { xa =>
    val stamp = UUID.randomUUID().toString.take(8)
    val founderEmail = s"founder-$stamp@household.test"
    val mailer = new StubMailer(xa)
    for {
      dev <- DevAuth.generate("https://cognito-idp.eu-west-1.amazonaws.com/pool-link", "web-client")
      auth = Auth(
        dev.jwks,
        "https://cognito-idp.eu-west-1.amazonaws.com/pool-link",
        "web-client",
        Principals.resolver(xa)
      )
      created <- Tenants.create(
        xa,
        mailer,
        "test-secret",
        Tenants.CreateTenantReq(s"Household $stamp", s"hh-$stamp", Tenants.PrincipalReq("Founder", founderEmail))
      )
      tenantResp <- IO.fromEither(created.left.map(e => new RuntimeException(e._2.detail)))

      nativeTok = dev.mint(founderEmail, "principal")
      p0 <- auth
        .securityLogic(nativeTok)
        .flatMap(r => IO.fromEither(r.left.map(e => new RuntimeException(e._2.detail))))

      // Initial state: 1 login identity (cognito_native), cannot unlink last remaining login
      initialIds <- Me
        .getIdentities(xa, p0)
        .flatMap(r => IO.fromEither(r.left.map(e => new RuntimeException(e._2.detail))))
      unlinkLast <- Me.unlinkIdentity(xa, p0, initialIds.identities.head.id)

      // Link Google (with personal @gmail.com!) + Apple (with @privaterelay.appleid.com!) + Okta OIDC
      googleTok = dev.mint(s"founder.$stamp@gmail.com", "staff", provider = Some("Google"))
      appleTok = dev.mint(s"relay-$stamp@privaterelay.appleid.com", "staff", provider = Some("SignInWithApple"))
      oktaTok = dev.mint(s"founder-$stamp@okta.corp", "staff", provider = Some("Okta"))

      linkedGoogle <- Me.linkIdentity(auth, xa, p0, Me.LinkIdentityReq(googleTok, Some("Personal Gmail")))
      linkedApple <- Me.linkIdentity(auth, xa, p0, Me.LinkIdentityReq(appleTok, Some("Apple ID")))
      linkedOkta <- Me.linkIdentity(auth, xa, p0, Me.LinkIdentityReq(oktaTok, Some("Okta SSO")))

      // Authenticate using Google, Apple, and Okta tokens — all 3 resolve to the exact same Principal & Tenant!
      pGoogle <- auth.securityLogic(googleTok)
      pApple <- auth.securityLogic(appleTok)
      pOkta <- auth.securityLogic(oktaTok)

      // Another user in another workspace CANNOT hijack the already-linked Google identity (409 Conflict)
      otherEmail = s"other-$stamp@rival.test"
      _ <- Tenants.create(
        xa,
        mailer,
        "test-secret",
        Tenants.CreateTenantReq(s"Rival $stamp", s"rv-$stamp", Tenants.PrincipalReq("Rival", otherEmail))
      )
      otherP <- auth
        .securityLogic(dev.mint(otherEmail, "principal"))
        .flatMap(r => IO.fromEither(r.left.map(e => new RuntimeException(e._2.detail))))
      hijackAttempt <- Me.linkIdentity(auth, xa, otherP, Me.LinkIdentityReq(googleTok, None))

      // Unlink Okta & Apple cleanly while keeping Google + Workspace email
      oktaId <- IO.fromEither(linkedOkta.map(_.id).left.map(e => new RuntimeException(e._2.detail)))
      unlinkedOkta <- Me.unlinkIdentity(xa, p0, oktaId)
      afterUnlink <- Me
        .getIdentities(xa, p0)
        .flatMap(r => IO.fromEither(r.left.map(e => new RuntimeException(e._2.detail))))
    } yield expect(initialIds.identities.size == 1) and
      expect(!initialIds.canUnlink) and
      expect(unlinkLast.left.exists(_._1 == StatusCode.Conflict)) and
      expect(linkedGoogle.isRight) and
      expect(linkedApple.isRight) and
      expect(
        pGoogle.exists(p =>
          p.userId == tenantResp.principalUserId && p.tenantId == tenantResp.tenantId && p.role == "principal"
        )
      ) and
      expect(
        pApple.exists(p =>
          p.userId == tenantResp.principalUserId && p.tenantId == tenantResp.tenantId && p.role == "principal"
        )
      ) and
      expect(
        pOkta.exists(p =>
          p.userId == tenantResp.principalUserId && p.tenantId == tenantResp.tenantId && p.role == "principal"
        )
      ) and
      expect(hijackAttempt.left.exists(_._1 == StatusCode.Conflict)) and
      expect(unlinkedOkta.isRight) and
      expect(afterUnlink.identities.map(_.provider).toSet == Set("cognito_native", "google", "apple"))
  }

  test(
    "founder invites a workspace member, member accepts via Google login, and later attaches Apple as a second login"
  ) { xa =>
    val stamp = UUID.randomUUID().toString.take(8)
    val founderEmail = s"admin-$stamp@estate.test"
    val memberEmail = s"manager-$stamp@estate.test"
    val mailer = new StubMailer(xa)
    for {
      dev <- DevAuth.generate("https://cognito-idp.eu-west-1.amazonaws.com/pool-inv", "web-client")
      auth = Auth(
        dev.jwks,
        "https://cognito-idp.eu-west-1.amazonaws.com/pool-inv",
        "web-client",
        Principals.resolver(xa)
      )
      created <- Tenants.create(
        xa,
        mailer,
        "test-secret",
        Tenants.CreateTenantReq(s"Estate $stamp", s"est-$stamp", Tenants.PrincipalReq("Estate Founder", founderEmail))
      )
      tenantResp <- IO.fromEither(created.left.map(e => new RuntimeException(e._2.detail)))
      adminP <- auth
        .securityLogic(dev.mint(founderEmail, "principal"))
        .flatMap(r => IO.fromEither(r.left.map(e => new RuntimeException(e._2.detail))))

      // Invite member as 'manager' (also creates HR roster record)
      invRes <- WorkspaceUsers.inviteUser(
        xa,
        mailer,
        adminP,
        WorkspaceUsers.InviteUserReq(
          displayName = "Clara Vance",
          email = memberEmail,
          role = "manager",
          propertyIds = None,
          createPersonRecord = Some(true),
          jobTitle = Some("Estate Manager")
        )
      )
      invited <- IO.fromEither(invRes.left.map(e => new RuntimeException(e._2.detail)))
      rawToken = invited.invitePath.stripPrefix("/accept-invite?token=")

      // Preview public invite before accepting
      preview <- WorkspaceUsers.previewInvite(xa, rawToken)

      // Accept invite using a personal Google login (different email from the invited work email!)
      claraGoogleTok = dev.mint(s"clara.personal.$stamp@gmail.com", "staff", provider = Some("Google"))
      acceptedRes <- WorkspaceUsers.acceptInvite(
        auth,
        xa,
        Some(dev),
        WorkspaceUsers.AcceptInviteReq(rawToken, Some("Clara Vance"), Some(claraGoogleTok))
      )
      accepted <- IO.fromEither(acceptedRes.left.map(e => new RuntimeException(e._2.detail)))

      // Clara signs in with her Google token -> resolves to the workspace 'manager' user in Estate tenant!
      claraP <- auth
        .securityLogic(claraGoogleTok)
        .flatMap(r => IO.fromEither(r.left.map(e => new RuntimeException(e._2.detail))))

      // Later, Clara (a 'manager', NOT a '*:admin'!) configures an Apple login on her own account via /api/me/identities/link
      claraAppleTok = dev.mint(
        s"clara.apple.$stamp@privaterelay.appleid.com",
        "staff",
        provider = Some("SignInWithApple")
      )
      claraLinkedApple <- Me.linkIdentity(auth, xa, claraP, Me.LinkIdentityReq(claraAppleTok, Some("Clara iPhone")))
      claraViaApple <- auth.securityLogic(claraAppleTok)

      // Workspace users list reflects Clara as 'active' with ['google', 'apple'] providers, isolated from other tenants
      wsUsers <- WorkspaceUsers
        .listUsers(xa, adminP)
        .flatMap(r => IO.fromEither(r.left.map(e => new RuntimeException(e._2.detail))))
    } yield expect(preview.exists(p => p.status == "pending" && p.role == "manager" && p.email == memberEmail)) and
      expect(accepted.accepted && accepted.linkedProvider == "google") and
      expect(claraP.tenantId == tenantResp.tenantId && claraP.role == "manager" && claraP.email == memberEmail) and
      expect(claraLinkedApple.isRight) and
      expect(
        claraViaApple.exists(p => p.userId == claraP.userId && p.tenantId == tenantResp.tenantId && p.role == "manager")
      ) and
      expect(
        wsUsers.exists(u =>
          u.id == claraP.userId && u.status == "active" && u.providers.toSet == Set("google", "apple")
        )
      )
  }
}
