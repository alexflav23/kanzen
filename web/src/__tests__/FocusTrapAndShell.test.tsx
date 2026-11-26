import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { useRef, useState } from "react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { useFocusTrap } from "../components/useFocusTrap";

vi.mock("../services/auth", async (orig) => ({
  ...(await orig<typeof import("../services/auth")>()),
  getMe: vi.fn(async () => ({
    userId: "u1",
    name: "Flavian",
    email: "flavian@kanzen.local",
    role: "principal",
    permissions: [{ resource: "*", field: null, level: "admin" }],
    impersonatedBy: null,
  })),
}));

import { App } from "../App";
import { AuthProvider } from "../state/AuthContext";
import { ThemeProvider } from "../theme/ThemeContext";

function TrapHarness() {
  const [open, setOpen] = useState(false);
  const dialogRef = useRef<HTMLDivElement>(null);
  useFocusTrap({ open, containerRef: dialogRef, onEscape: () => setOpen(false) });
  return (
    <div>
      <button type="button" data-testid="trigger" onClick={() => setOpen(true)}>
        Open modal
      </button>
      {open && (
        <div ref={dialogRef} role="dialog" aria-modal="true" aria-label="Test modal" tabIndex={-1}>
          <button type="button" data-testid="first-btn">First</button>
          <button type="button" data-testid="second-btn">Second</button>
        </div>
      )}
    </div>
  );
}

describe("Modal focus trap + responsive mobile preview (#25 & #11)", () => {
  beforeEach(() => {
    localStorage.clear();
  });

  it("traps Tab / Shift+Tab inside the dialog, closes on Escape, and restores focus to the trigger", () => {
    render(<TrapHarness />);
    const trigger = screen.getByTestId("trigger");
    trigger.focus();
    expect(document.activeElement).toBe(trigger);

    fireEvent.click(trigger);
    const first = screen.getByTestId("first-btn");
    const second = screen.getByTestId("second-btn");
    expect(document.activeElement).toBe(first);

    // Shift+Tab from first wraps to last
    fireEvent.keyDown(document, { key: "Tab", shiftKey: true });
    expect(document.activeElement).toBe(second);

    // Tab from last wraps back to first
    fireEvent.keyDown(document, { key: "Tab" });
    expect(document.activeElement).toBe(first);

    // Escape closes and returns focus to trigger
    fireEvent.keyDown(document, { key: "Escape" });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(document.activeElement).toBe(trigger);
  });

  it("toggles the shell mobile-preview viewport frame and opens/closes the mobile navigation drawer", async () => {
    localStorage.setItem("kanzen.token", "dev.token");
    localStorage.setItem("kanzen.persona", JSON.stringify({ name: "Flavian", email: "flavian@kanzen.local", role: "principal" }));

    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <AuthProvider>
          <ThemeProvider>
            <App />
          </ThemeProvider>
        </AuthProvider>
      </QueryClientProvider>,
    );

    await screen.findByText("Inventory");
    const previewToggle = screen.getByTestId("mobile-preview-toggle");
    expect(previewToggle).toHaveAttribute("aria-pressed", "false");

    fireEvent.click(previewToggle);
    expect(previewToggle).toHaveAttribute("aria-pressed", "true");
    expect(screen.getByTestId("mobile-preview-frame")).toBeInTheDocument();
    expect(localStorage.getItem("kanzen.mobilePreview")).toBe("1");

    const navToggle = screen.getByTestId("mobile-nav-toggle");
    expect(navToggle).toHaveAttribute("aria-expanded", "false");
    fireEvent.click(navToggle);
    expect(navToggle).toHaveAttribute("aria-expanded", "true");
    expect(screen.getByTestId("mobile-nav-scrim")).toBeInTheDocument();

    fireEvent.click(screen.getByTestId("mobile-nav-scrim"));
    expect(navToggle).toHaveAttribute("aria-expanded", "false");

    fireEvent.click(previewToggle);
    expect(screen.getByTestId("app-shell")).toBeInTheDocument();
  });

  it("drops an already-expired JWT session cleanly back to sign-in (#11 expiry lifecycle)", async () => {
    const expiredPayload = btoa(
      JSON.stringify({ email: "flavian@kanzen.local", "custom:role": "principal", exp: Math.floor(Date.now() / 1000) - 60 }),
    );
    localStorage.setItem("kanzen.token", `eyJhbGciOiJSUzI1NiJ9.${expiredPayload}.sig`);

    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <AuthProvider>
          <ThemeProvider>
            <App />
          </ThemeProvider>
        </AuthProvider>
      </QueryClientProvider>,
    );

    await waitFor(() => expect(screen.getByTestId("dev-login")).toBeInTheDocument());
    expect(localStorage.getItem("kanzen.token")).toBeNull();
  });
});
