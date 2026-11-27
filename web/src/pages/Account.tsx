import * as stylex from "@stylexjs/stylex";
import { useLocation } from "react-router-dom";
import { colors, radius } from "../styles/tokens.stylex";
import { Card } from "../components/Card";
import { Pill } from "../components/Pill";
import { AvatarSlot } from "../components/AvatarSlot";
import { ColourPicker } from "../components/ColourPicker";
import { ThemePickerCard } from "../components/ThemePicker";
import { SignInMethodsCard } from "../features/account/SignInMethodsCard";
import { useAuth } from "../state/AuthContext";
import { setMyPhoto } from "../services/auth";

const styles = stylex.create({
  header: { marginBottom: "22px" },
  eyebrow: {
    fontSize: "11px",
    letterSpacing: "0.08em",
    textTransform: "uppercase",
    color: colors.ink3,
    marginBottom: "8px",
    fontWeight: 600,
  },
  title: {
    fontSize: "30px",
    fontWeight: 600,
    letterSpacing: "-0.02em",
    color: colors.ink,
  },
  desc: {
    color: colors.ink3,
    marginTop: "6px",
    fontSize: "14px",
    maxWidth: "660px",
    lineHeight: 1.5,
  },
  welcomeBanner: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "12px",
    padding: "14px 18px",
    marginBottom: "20px",
    borderRadius: radius.md,
    border: `1px solid ${colors.accent}`,
    backgroundColor: colors.accentSoft,
    color: colors.ink,
    fontSize: "13.5px",
  },
  welcomeTitle: {
    fontWeight: 600,
    marginBottom: "2px",
  },
  welcomeSub: {
    fontSize: "12.5px",
    color: colors.ink2,
  },
  stack: {
    display: "flex",
    flexDirection: "column",
    gap: "18px",
  },
  profileCard: {
    padding: "22px 24px",
    display: "flex",
    alignItems: "center",
    gap: "18px",
    flexWrap: "wrap",
  },
  profileInfo: {
    flex: 1,
    minWidth: "220px",
  },
  profileName: {
    fontSize: "19px",
    fontWeight: 600,
    color: colors.ink,
  },
  profileEmail: {
    fontSize: "13.5px",
    color: colors.ink3,
    marginTop: "3px",
  },
  pills: {
    display: "flex",
    gap: "8px",
    alignItems: "center",
  },
});

/**
 * `/account` — Self-service profile, appearance, and multi-login sign-in methods page.
 * Reachable by EVERY authenticated user (`principal`, `manager`, `staff`) from the sidebar account card.
 */
export function Account() {
  const { token, me, persona, role, refreshMe } = useAuth();
  const location = useLocation();
  const params = new URLSearchParams(location.search);
  const isWelcome = params.get("welcome") === "1";
  const isLinked = params.get("linked") === "1";

  const displayName = me?.name || persona?.name || "Workspace member";
  const email = me?.email || persona?.email || "";
  const effectiveRole = role ?? persona?.role ?? "member";

  return (
    <div data-testid="account-page">
      <header {...stylex.props(styles.header)}>
        <div {...stylex.props(styles.eyebrow)}>Personal · account &amp; security</div>
        <h1 {...stylex.props(styles.title)}>Account &amp; sign-in</h1>
        <p {...stylex.props(styles.desc)}>
          Manage how you sign in to Kanzen across devices and providers, and personalise your workspace profile.
        </p>
      </header>

      {(isWelcome || isLinked) && (
        <div {...stylex.props(styles.welcomeBanner)} role="status" data-testid="account-welcome-banner">
          <div>
            <div {...stylex.props(styles.welcomeTitle)}>
              {isWelcome ? "Welcome to your workspace!" : "Sign-in method linked"}
            </div>
            <div {...stylex.props(styles.welcomeSub)}>
              {isWelcome
                ? "Your account is active. You can connect additional logins (Apple, Google, or SSO) below whenever you like."
                : "You can now use your newly connected login method anytime you sign in."}
            </div>
          </div>
          <Pill tone="accent">Active</Pill>
        </div>
      )}

      <div {...stylex.props(styles.stack)}>
        <Card style={styles.profileCard}>
          <AvatarSlot
            name={displayName}
            photoUrl={me?.photoUrl}
            colour={me?.colour}
            size={56}
            label="Update your profile photo"
            testId="account-avatar"
            onUploaded={async (docId) => {
              await setMyPhoto(token, docId);
              await refreshMe();
            }}
          />
          <div {...stylex.props(styles.profileInfo)}>
            <div {...stylex.props(styles.profileName)}>{displayName}</div>
            <div {...stylex.props(styles.profileEmail)}>{email}</div>
          </div>
          <div {...stylex.props(styles.pills)}>
            <Pill tone="accent">{effectiveRole}</Pill>
          </div>
        </Card>

        <SignInMethodsCard />

        {me && <ColourPicker name={me.name} current={me.colour} />}

        <ThemePickerCard />
      </div>
    </div>
  );
}
