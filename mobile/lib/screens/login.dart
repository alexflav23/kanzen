import 'package:flutter/material.dart';
import '../navigation/deep_link_router.dart';
import '../state/session.dart';
import '../theme.dart';

/// F01/F47 — Mobile sign-in screen styled in the signature Kanzen obsidian &
/// champagne-gold palette (`#08080A` / `#131210` / `#DFB96B` / `#F6F1E7`).
///
/// Presents AWS Cognito Hosted UI (OAuth2 + PKCE S256 / passkeys) as the
/// primary sign-in action and clearly separates Demo Mode persona switching for
/// local sandbox development.
class LoginScreen extends StatefulWidget {
  final Session session;
  final DeepLinkRouter? deepLinkRouter;

  const LoginScreen(
    this.session, {
    super.key,
    this.deepLinkRouter,
  });

  @override
  State<LoginScreen> createState() => _LoginScreenState();
}

class _LoginScreenState extends State<LoginScreen> {
  String? _busyKey;

  Future<void> _signInCognito() async {
    setState(() => _busyKey = 'cognito');
    await widget.session.signInWithCognito();
    if (mounted) setState(() => _busyKey = null);
  }

  Future<void> _signInDemo(Persona p) async {
    setState(() => _busyKey = p.email);
    await widget.session.signInDev(p);
    if (mounted) setState(() => _busyKey = null);
  }

  @override
  Widget build(BuildContext context) {
    final pendingUri = widget.deepLinkRouter?.pendingUri;

    return Scaffold(
      key: const Key('kanzen-login-screen'),
      backgroundColor: KSig.bg,
      body: SafeArea(
        child: Center(
          child: SingleChildScrollView(
            padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 16),
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 420),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  // Signature crest & header
                  Row(
                    mainAxisAlignment: MainAxisAlignment.center,
                    children: [
                      Container(
                        width: 44,
                        height: 44,
                        alignment: Alignment.center,
                        decoration: BoxDecoration(
                          color: KSig.bgElev,
                          border: Border.all(color: KSig.lineStrong),
                          borderRadius: BorderRadius.circular(12),
                        ),
                        child: const Text(
                          '完',
                          style: TextStyle(
                            fontSize: 24,
                            color: KSig.gold,
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                      ),
                      const SizedBox(width: 12),
                      const Flexible(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              'Kanzen',
                              style: TextStyle(
                                fontSize: 24,
                                fontWeight: FontWeight.w600,
                                color: KSig.ink,
                                letterSpacing: -0.5,
                              ),
                            ),
                            Text(
                              'Companion — sign in to continue',
                              style: TextStyle(color: KSig.ink3, fontSize: 13),
                            ),
                          ],
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 18),

                  if (pendingUri != null) ...[
                    Container(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 12,
                        vertical: 9,
                      ),
                      decoration: BoxDecoration(
                        color: KSig.goldSoft,
                        border: Border.all(color: KSig.lineStrong),
                        borderRadius: BorderRadius.circular(10),
                      ),
                      child: Row(
                        children: [
                          const Icon(
                            Icons.link,
                            size: 16,
                            color: KSig.gold,
                          ),
                          const SizedBox(width: 8),
                          Expanded(
                            child: Text(
                              'Sign in to open ${pendingUri.path.isEmpty ? pendingUri.toString() : pendingUri.path}',
                              style: const TextStyle(
                                color: KSig.ink2,
                                fontSize: 12,
                              ),
                            ),
                          ),
                        ],
                      ),
                    ),
                    const SizedBox(height: 14),
                  ],

                  // Primary Production Auth: AWS Cognito Hosted UI (PKCE S256)
                  Container(
                    padding: const EdgeInsets.all(18),
                    decoration: KSig.elevatedCard,
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        const Row(
                          children: [
                            Icon(
                              Icons.verified_user_outlined,
                              size: 16,
                              color: KSig.gold,
                            ),
                            SizedBox(width: 8),
                            Text(
                              'HOUSEHOLD SIGN-IN',
                              style: TextStyle(
                                color: KSig.gold,
                                fontSize: 11,
                                fontWeight: FontWeight.w600,
                                letterSpacing: 0.9,
                              ),
                            ),
                          ],
                        ),
                        const SizedBox(height: 6),
                        const Text(
                          'Authenticate with Cognito Hosted UI (Passkey, SSO & MFA · PKCE S256).',
                          style: TextStyle(
                            color: KSig.ink3,
                            fontSize: 12.5,
                            height: 1.35,
                          ),
                        ),
                        const SizedBox(height: 14),
                        FilledButton.icon(
                          key: const Key('cognito-sign-in-button'),
                          onPressed: _busyKey == null ? _signInCognito : null,
                          style: FilledButton.styleFrom(
                            backgroundColor: KSig.gold,
                            foregroundColor: KSig.goldInk,
                            disabledBackgroundColor:
                                KSig.gold.withValues(alpha: 0.45),
                            padding: const EdgeInsets.symmetric(vertical: 13),
                            shape: RoundedRectangleBorder(
                              borderRadius: BorderRadius.circular(10),
                            ),
                          ),
                          icon: _busyKey == 'cognito'
                              ? const SizedBox(
                                  width: 16,
                                  height: 16,
                                  child: CircularProgressIndicator(
                                    strokeWidth: 2,
                                    color: KSig.goldInk,
                                  ),
                                )
                              : const Icon(Icons.lock_open_rounded, size: 18),
                          label: Text(
                            _busyKey == 'cognito'
                                ? 'Signing in…'
                                : 'Sign in with Cognito',
                            style: const TextStyle(
                              fontWeight: FontWeight.w600,
                              fontSize: 14,
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),

                  const SizedBox(height: 18),

                  // Explicit separator between real Cognito auth and Demo Mode
                  Row(
                    children: [
                      const Expanded(
                        child: Divider(color: KSig.line, height: 1),
                      ),
                      Padding(
                        padding: const EdgeInsets.symmetric(horizontal: 10),
                        child: Text(
                          'DEMO MODE · LOCAL SANDBOX',
                          style: const TextStyle(
                            color: KSig.ink4,
                            fontSize: 10.5,
                            fontWeight: FontWeight.w600,
                            letterSpacing: 0.9,
                          ),
                        ),
                      ),
                      const Expanded(
                        child: Divider(color: KSig.line, height: 1),
                      ),
                    ],
                  ),
                  const SizedBox(height: 12),

                  // Compact 2x2 grid so all 4 Demo Mode personas stay visible
                  // without scrolling even on small viewports.
                  GridView.count(
                    crossAxisCount: 2,
                    shrinkWrap: true,
                    physics: const NeverScrollableScrollPhysics(),
                    mainAxisSpacing: 8,
                    crossAxisSpacing: 8,
                    childAspectRatio: 2.85,
                    children: [
                      for (final p in kPersonas) _demoPersonaCard(p),
                    ],
                  ),

                  if (widget.session.error != null) ...[
                    const SizedBox(height: 14),
                    Container(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 12,
                        vertical: 10,
                      ),
                      decoration: BoxDecoration(
                        color: KSig.dangerSoft,
                        borderRadius: BorderRadius.circular(10),
                      ),
                      child: Text(
                        widget.session.error!,
                        textAlign: TextAlign.center,
                        style: const TextStyle(
                          color: KSig.danger,
                          fontSize: 12.5,
                        ),
                      ),
                    ),
                  ],
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _demoPersonaCard(Persona p) {
    final busy = _busyKey == p.email;
    return Material(
      color: Colors.transparent,
      child: InkWell(
        key: Key('demo-persona-${p.name.toLowerCase()}'),
        onTap: _busyKey == null ? () => _signInDemo(p) : null,
        borderRadius: BorderRadius.circular(12),
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
          decoration: KSig.card,
          child: Row(
            children: [
              CircleAvatar(
                radius: 14,
                backgroundColor: KSig.goldSoft,
                child: Text(
                  p.name[0],
                  style: const TextStyle(
                    color: KSig.gold,
                    fontWeight: FontWeight.w600,
                    fontSize: 12,
                  ),
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: Column(
                  mainAxisAlignment: MainAxisAlignment.center,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      p.name,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(
                        fontWeight: FontWeight.w600,
                        color: KSig.ink,
                        fontSize: 13.5,
                      ),
                    ),
                    Text(
                      p.role,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(color: KSig.ink3, fontSize: 11),
                    ),
                  ],
                ),
              ),
              if (busy)
                const SizedBox(
                  width: 14,
                  height: 14,
                  child: CircularProgressIndicator(
                    strokeWidth: 2,
                    color: KSig.gold,
                  ),
                )
              else
                const Icon(Icons.chevron_right, size: 16, color: KSig.ink3),
            ],
          ),
        ),
      ),
    );
  }
}
