import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi, type Mock } from "vitest";
import { AuthProvider } from "../state/AuthContext";

vi.mock("../services/auth", async (orig) => ({ ...(await orig<typeof import("../services/auth")>()), getMe: vi.fn() }));
vi.mock("../services/tags", () => ({ listTags: vi.fn(), createTag: vi.fn() }));
vi.mock("../services/templates", () => ({
  listTemplates: vi.fn(),
  saveTemplate: vi.fn(),
  migrateTemplateKey: vi.fn(),
  migrateTemplateOption: vi.fn(),
  TEMPLATE_FIELD_TYPES: ["string", "text", "number", "money", "date", "bool", "enum", "select", "url"],
}));
vi.mock("../services/extensibility", () => ({
  listExtTags: vi.fn(),
  deleteExtTag: vi.fn(),
  mergeExtTag: vi.fn(),
  listTaxonomies: vi.fn(),
  createTaxonomy: vi.fn(),
  listNodes: vi.fn(),
  addNode: vi.fn(),
  updateNode: vi.fn(),
  deleteNode: vi.fn(),
  listCustomFields: vi.fn(),
  createCustomField: vi.fn(),
  updateCustomField: vi.fn(),
  migrateCustomFieldOption: vi.fn(),
  renameCustomFieldKey: vi.fn(),
  deleteCustomField: vi.fn(),
  ENTITY_TYPES: ["asset", "vendor", "person"],
  FIELD_TYPES: ["text", "number", "money", "date", "bool", "enum", "select", "url"],
}));

import { Customization } from "../pages/Customization";
import { getMe } from "../services/auth";
import { createTag } from "../services/tags";
import { listTemplates } from "../services/templates";
import {
  listExtTags,
  mergeExtTag,
  listTaxonomies,
  listNodes,
  updateNode,
  listCustomFields,
  createCustomField,
  migrateCustomFieldOption,
} from "../services/extensibility";

const render_ = () =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <AuthProvider>
        <MemoryRouter>
          <Customization />
        </MemoryRouter>
      </AuthProvider>
    </QueryClientProvider>,
  );

beforeEach(() => {
  localStorage.setItem("kanzen.token", "t");
  (getMe as Mock).mockResolvedValue({
    userId: "u1",
    name: "Toby",
    email: "t@k.local",
    role: "principal",
    permissions: [{ resource: "*", field: null, level: "admin" }],
    impersonatedBy: null,
  });
  (listExtTags as Mock).mockResolvedValue([
    { id: "t1", name: "Heirloom", usageCount: 3 },
    { id: "t2", name: "Archive", usageCount: 0 },
  ]);
  (mergeExtTag as Mock).mockReset().mockResolvedValue({ deletedTagId: "t1", targetTagId: "t2", migratedCount: 3 });
  (createTag as Mock).mockReset().mockResolvedValue({ id: "t3", name: "Insured" });
  (listTemplates as Mock).mockResolvedValue([
    {
      id: "tpl-1",
      verticalKey: "watch",
      name: "Watch",
      version: 1,
      isTenantOverride: false,
      fields: [{ key: "serial", fieldType: "string", required: false, displayLabel: "Serial No.", options: [] }],
    },
  ]);
  (listTaxonomies as Mock).mockResolvedValue([{ id: "x1", name: "Regions", appliesTo: "asset", isSystem: false }]);
  (listNodes as Mock).mockResolvedValue([{ id: "n1", parentId: null, name: "Switzerland", sortOrder: 0, usageCount: 2 }]);
  (updateNode as Mock).mockReset().mockResolvedValue({ id: "n1", parentId: null, name: "Geneva", sortOrder: 0, usageCount: 2 });
  (listCustomFields as Mock).mockResolvedValue([
    {
      id: "f1",
      entityType: "asset",
      key: "condition_grade",
      label: "Condition grade",
      displayLabel: "Condition grade",
      type: "select",
      enumValues: ["mint", "good"],
      options: [
        { id: "o1", value: "mint", label: "Mint", sortOrder: 0, deprecated: false },
        { id: "o2", value: "good", label: "Good", sortOrder: 1, deprecated: false },
      ],
      sensitive: false,
      required: false,
      sortOrder: 0,
    },
  ]);
  (createCustomField as Mock).mockReset().mockResolvedValue({
    id: "f2",
    entityType: "asset",
    key: "k",
    label: "L",
    type: "text",
    enumValues: null,
    options: [],
    sensitive: false,
  });
  (migrateCustomFieldOption as Mock).mockReset().mockResolvedValue({
    field: {
      id: "f1",
      entityType: "asset",
      key: "condition_grade",
      label: "Condition grade",
      type: "select",
      enumValues: ["pristine"],
      options: [],
      sensitive: false,
    },
    fromValue: "mint",
    toValue: "pristine",
    recordsMigrated: 4,
  });
});

describe("Customization", () => {
  it("renders tags with usage counts, custom fields, category templates, and taxonomies", async () => {
    render_();
    expect(await screen.findByText("Tags")).toBeInTheDocument();
    expect(screen.getByText("Custom fields")).toBeInTheDocument();
    expect(screen.getByText("Category templates")).toBeInTheDocument();
    expect(screen.getByText("Taxonomies")).toBeInTheDocument();
    expect(await screen.findByText("Heirloom")).toBeInTheDocument();
    expect(screen.getByTestId("tag-usage-Heirloom")).toHaveTextContent("(3)");
    expect(await screen.findByTestId("field-row")).toHaveTextContent("Condition grade");
  });

  it("protects in-use tag deletion and supports merging into another tag", async () => {
    render_();
    await screen.findByText("Heirloom");
    fireEvent.click(screen.getByLabelText("Delete tag Heirloom"));
    expect(await screen.findByTestId("tag-delete-guard")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Merge & delete" }));
    await waitFor(() => expect(mergeExtTag).toHaveBeenCalledWith("t", "t1", "t2"));
  });

  it("adds a tag and a select custom field with options", async () => {
    render_();
    fireEvent.change(await screen.findByLabelText("New tag"), { target: { value: "Insured" } });
    fireEvent.click(screen.getByRole("button", { name: "Add tag" }));
    await waitFor(() => expect(createTag).toHaveBeenCalledWith("Insured", "t"));

    fireEvent.change(screen.getByLabelText("Key"), { target: { value: "finish" } });
    fireEvent.change(screen.getByLabelText("Label"), { target: { value: "Finish" } });
    fireEvent.change(screen.getByLabelText("Type"), { target: { value: "select" } });
    fireEvent.change(screen.getByLabelText("Enum options"), { target: { value: "brushed, polished" } });
    fireEvent.click(screen.getByRole("button", { name: "Add field" }));
    await waitFor(() =>
      expect(createCustomField).toHaveBeenCalledWith(
        "t",
        expect.objectContaining({
          entityType: "asset",
          key: "finish",
          label: "Finish",
          type: "select",
          enumValues: ["brushed", "polished"],
        }),
      ),
    );
  });

  it("supports enum option value migration and taxonomy node rename", async () => {
    render_();
    await screen.findByTestId("field-row");
    fireEvent.click(screen.getByRole("button", { name: "Options" }));
    expect(await screen.findByTestId("enum-options-editor")).toBeInTheDocument();
    fireEvent.click(screen.getAllByRole("button", { name: "Migrate value" })[0]);
    fireEvent.change(screen.getByLabelText("Migrate 'mint' to option value"), { target: { value: "pristine" } });
    fireEvent.click(screen.getByRole("button", { name: "Confirm option migration" }));
    await waitFor(() =>
      expect(migrateCustomFieldOption).toHaveBeenCalledWith("t", "f1", {
        fromValue: "mint",
        toValue: "pristine",
        deprecateOld: true,
      }),
    );

    // Rename taxonomy node
    fireEvent.click(screen.getByRole("button", { name: "Rename" }));
    fireEvent.change(screen.getByLabelText("Rename node Switzerland"), { target: { value: "Geneva" } });
    fireEvent.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(updateNode).toHaveBeenCalledWith("t", "x1", "n1", expect.objectContaining({ name: "Geneva" })));
  });
});
