import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi } from "vitest";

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
import { ThemeProvider } from "../theme/ThemeContext";
import { AuthProvider } from "../state/AuthContext";

const seedSession = () => {
  localStorage.setItem("kanzen.token", "dev.token");
  localStorage.setItem(
    "kanzen.persona",
    JSON.stringify({ name: "Flavian", email: "flavian@kanzen.local", role: "principal" }),
  );
};

const renderApp = async () => {
  const view = render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <AuthProvider>
        <ThemeProvider>
          <App />
        </ThemeProvider>
      </AuthProvider>
    </QueryClientProvider>,
  );
  await waitFor(() => expect(screen.getByTestId("theme-toggle")).toBeInTheDocument());
  await screen.findByText("Inventory");
  return view;
};

describe("Theme engine", () => {
  beforeEach(() => {
    localStorage.clear();
    seedSession();
  });

  it("defaults to kanzen, cycles kanzen -> light -> dark -> kanzen, and persists", async () => {
    const { container } = await renderApp();
    const root = container.querySelector("[data-theme]")!;
    expect(root.getAttribute("data-theme")).toBe("kanzen");

    fireEvent.click(screen.getByTestId("theme-toggle"));
    expect(root.getAttribute("data-theme")).toBe("light");
    expect(localStorage.getItem("kanzen-theme")).toBe("light");

    fireEvent.click(screen.getByTestId("theme-toggle"));
    expect(root.getAttribute("data-theme")).toBe("dark");
    expect(localStorage.getItem("kanzen-theme")).toBe("dark");

    fireEvent.click(screen.getByTestId("theme-toggle"));
    expect(root.getAttribute("data-theme")).toBe("kanzen");
    expect(localStorage.getItem("kanzen-theme")).toBe("kanzen");
  });

  it("switches directly via the sidebar appearance quickbar", async () => {
    const { container } = await renderApp();
    const root = container.querySelector("[data-theme]")!;

    fireEvent.click(screen.getByTestId("theme-opt-dark"));
    expect(root.getAttribute("data-theme")).toBe("dark");
    expect(localStorage.getItem("kanzen-theme")).toBe("dark");

    fireEvent.click(screen.getByTestId("theme-opt-light"));
    expect(root.getAttribute("data-theme")).toBe("light");

    fireEvent.click(screen.getByTestId("theme-opt-kanzen"));
    expect(root.getAttribute("data-theme")).toBe("kanzen");
  });

  it("restores the saved theme on mount", async () => {
    localStorage.setItem("kanzen-theme", "dark");
    const { container, unmount } = await renderApp();
    expect(container.querySelector("[data-theme]")!.getAttribute("data-theme")).toBe("dark");
    unmount();

    localStorage.setItem("kanzen-theme", "light");
    const second = await renderApp();
    expect(second.container.querySelector("[data-theme]")!.getAttribute("data-theme")).toBe("light");
  });
});
