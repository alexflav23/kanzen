import * as stylex from "@stylexjs/stylex";
import { useEffect, useState, type ReactNode } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Link, useInRouterContext } from "react-router-dom";
import { colors, fonts, radius } from "../../styles/tokens.stylex";
import { Pill } from "../../components/Pill";
import { Alert, Check, Documents, External, Plus, Receipt, StarFill, Tasks, Trash, X } from "../../components/icons";
import { Loading, ErrorState } from "../../components/states";
import {
  addProductVendor,
  deleteProductVendor,
  getProductDetail,
  linkProductDocument,
  markStockStatus,
  proposeProductListItem,
  recordPurchaseEvent,
  recordStockMovement,
  unlinkProductDocument,
  updateProduct,
  updateProductVendor,
  type RecordMovementInput,
} from "../../services/products";
import { searchBrands, searchBrandModels } from "../../services/brands";
import { listLocations } from "../../services/locations";
import { listVendors } from "../../services/vendors";
import { listDocuments } from "../../services/documents";
import { listNodes, listTaxonomies } from "../../services/extensibility";
import type { Property } from "../../services/properties";

const styles = stylex.create({
  panel: {
    marginTop: "20px",
    borderRadius: radius.lg,
    border: `1px solid ${colors.lineStrong}`,
    backgroundColor: colors.bgElev,
    boxShadow: colors.shadow2,
    padding: "22px 24px",
    display: "flex",
    flexDirection: "column",
    gap: "20px",
  },
  topBar: { display: "flex", alignItems: "flex-start", justifyContent: "space-between", gap: "12px" },
  eyebrow: {
    fontSize: "11px",
    letterSpacing: "0.08em",
    textTransform: "uppercase",
    color: colors.ink3,
    fontWeight: 600,
    marginBottom: "4px",
  },
  heading: { fontSize: "20px", fontWeight: 600, color: colors.ink, margin: 0 },
  sub: { fontSize: "12.5px", color: colors.ink3, marginTop: "4px" },
  closeBtn: {
    padding: "6px 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink2,
    cursor: "pointer",
    display: "inline-flex",
    alignItems: "center",
    gap: "4px",
    fontSize: "12px",
  },
  grid2: {
    display: "grid",
    gridTemplateColumns: "repeat(auto-fit, minmax(220px, 1fr))",
    gap: "12px",
  },
  section: {
    borderTop: `1px solid ${colors.line}`,
    paddingTop: "16px",
    display: "flex",
    flexDirection: "column",
    gap: "10px",
  },
  sectionTitle: { fontSize: "13px", fontWeight: 600, color: colors.ink, display: "flex", alignItems: "center", gap: "6px" },
  field: { display: "flex", flexDirection: "column", gap: "4px" },
  label: { fontSize: "11.5px", color: colors.ink3, fontWeight: 500 },
  input: {
    padding: "7px 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.lineStrong}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "13px",
  },
  row: { display: "flex", alignItems: "center", gap: "8px", flexWrap: "wrap" },
  primaryBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "6px",
    padding: "7px 13px",
    borderRadius: radius.sm,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    cursor: "pointer",
    fontSize: "12.5px",
    fontWeight: 500,
  },
  warnBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "6px",
    padding: "7px 12px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.warn}`,
    backgroundColor: colors.warnSoft,
    color: colors.warn,
    cursor: "pointer",
    fontSize: "12.5px",
    fontWeight: 500,
  },
  dangerBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "6px",
    padding: "7px 12px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.danger}`,
    backgroundColor: colors.dangerSoft,
    color: colors.danger,
    cursor: "pointer",
    fontSize: "12.5px",
    fontWeight: 500,
  },
  ghostBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "5px",
    padding: "6px 11px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.lineStrong}`,
    backgroundColor: colors.bg,
    color: colors.ink2,
    cursor: "pointer",
    fontSize: "12px",
  },
  listItem: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "10px",
    padding: "9px 12px",
    borderRadius: radius.sm,
    backgroundColor: colors.bgSunken,
    fontSize: "12.5px",
  },
  mono: { fontFamily: fonts.mono, fontSize: "12px" },
  muted: { fontSize: "12px", color: colors.ink3 },
  link: {
    display: "inline-flex",
    alignItems: "center",
    gap: "4px",
    color: colors.accent,
    textDecoration: "none",
    fontSize: "12.5px",
    fontWeight: 500,
  },
  chipRow: { display: "flex", gap: "6px", flexWrap: "wrap" },
  suggestionChip: {
    padding: "3px 8px",
    borderRadius: radius.pill,
    border: `1px solid ${colors.lineStrong}`,
    backgroundColor: colors.bg,
    color: colors.ink2,
    fontSize: "11.5px",
    cursor: "pointer",
  },
});

function SafeNavLink({ to, children, testId }: { to: string; children: ReactNode; testId?: string }) {
  const inRouter = useInRouterContext();
  if (inRouter) {
    return (
      <Link to={to} {...stylex.props(styles.link)} data-testid={testId}>
        {children}
      </Link>
    );
  }
  return (
    <a href={to} {...stylex.props(styles.link)} data-testid={testId}>
      {children}
    </a>
  );
}

type Props = {
  productId: string;
  token: string | null;
  canManage: boolean;
  canMarkStock: boolean;
  properties: Property[];
  onClose: () => void;
};

export function ProductDetailDrawer({
  productId,
  token,
  canManage,
  canMarkStock,
  properties,
  onClose,
}: Props) {
  const qc = useQueryClient();
  const detailQ = useQuery({
    queryKey: ["product-detail", productId, token],
    queryFn: () => getProductDetail(productId, token),
    enabled: Boolean(token && productId),
  });

  const [editName, setEditName] = useState("");
  const [editSpec, setEditSpec] = useState("");
  const [editUnit, setEditUnit] = useState("");
  const [editPropertyId, setEditPropertyId] = useState("");
  const [editLocationId, setEditLocationId] = useState("");
  const [editTaxonomyNodeId, setEditTaxonomyNodeId] = useState("");
  const [editBrandId, setEditBrandId] = useState<string | null>(null);
  const [brandSearch, setBrandSearch] = useState("");
  const [editMinQty, setEditMinQty] = useState("");
  const [editReorderQty, setEditReorderQty] = useState("");
  const [editCadenceDays, setEditCadenceDays] = useState("");

  // Stock movement form state
  const [moveReason, setMoveReason] = useState<RecordMovementInput["reason"]>("restock");
  const [moveDelta, setMoveDelta] = useState("2");
  const [moveNotes, setMoveNotes] = useState("");
  const [staffNote, setStaffNote] = useState("");

  // Supplier form state
  const [supVendorId, setSupVendorId] = useState("");
  const [supName, setSupName] = useState("");
  const [supUrl, setSupUrl] = useState("");
  const [supSku, setSupSku] = useState("");
  const [supPriceMinor, setSupPriceMinor] = useState("");
  const [supPreferred, setSupPreferred] = useState(true);

  // Document attachment & purchase event state
  const [selectedDocId, setSelectedDocId] = useState("");
  const [purchaseDate, setPurchaseDate] = useState(() => new Date().toISOString().slice(0, 10));
  const [purchaseQty, setPurchaseQty] = useState("1");

  useEffect(() => {
    const p = detailQ.data?.product;
    if (!p) return;
    setEditName(p.name);
    setEditSpec(p.preferredSpec ?? "");
    setEditUnit(p.unit ?? "");
    setEditPropertyId(p.propertyId ?? "");
    setEditLocationId(p.locationId ?? "");
    setEditTaxonomyNodeId(p.taxonomyNodeId ?? "");
    setEditBrandId(p.brandId ?? null);
    setBrandSearch(p.brandName ?? "");
    setEditMinQty(p.minStockQty != null ? String(p.minStockQty) : "");
    setEditReorderQty(p.reorderQty != null ? String(p.reorderQty) : "");
    setEditCadenceDays(p.manualCadenceDays != null ? String(p.manualCadenceDays) : "");
  }, [detailQ.data?.product]);

  const locationsQ = useQuery({
    queryKey: ["locations", editPropertyId, token],
    queryFn: () => listLocations(editPropertyId, token),
    enabled: Boolean(token && editPropertyId),
  });

  const taxonomiesQ = useQuery({
    queryKey: ["taxonomies", token],
    queryFn: () => listTaxonomies(token),
    enabled: Boolean(token && canManage),
  });
  const firstTaxId = taxonomiesQ.data?.[0]?.id ?? "";
  const taxNodesQ = useQuery({
    queryKey: ["taxonomy-nodes", firstTaxId, token],
    queryFn: () => listNodes(token, firstTaxId),
    enabled: Boolean(token && canManage && firstTaxId),
  });

  const vendorsQ = useQuery({
    queryKey: ["vendors-list", token],
    queryFn: () => listVendors(token),
    enabled: Boolean(token && canManage),
  });

  const docsQ = useQuery({
    queryKey: ["documents-picker", token],
    queryFn: () => listDocuments(token),
    enabled: Boolean(token && canManage),
  });

  const brandsQ = useQuery({
    queryKey: ["brand-autocomplete", brandSearch, token],
    queryFn: () => searchBrands("supplies", brandSearch, token, 5),
    enabled: Boolean(token && canManage && brandSearch.trim().length >= 1),
  });

  const modelsQ = useQuery({
    queryKey: ["brand-model-autocomplete", brandSearch, editSpec, token],
    queryFn: () => searchBrandModels({ brand: brandSearch, q: editSpec, limit: 5 }, token),
    enabled: Boolean(token && canManage && brandSearch.trim().length >= 2),
  });

  const refreshAll = () => {
    void qc.invalidateQueries({ queryKey: ["product-detail", productId] });
    void qc.invalidateQueries({ queryKey: ["products"] });
    void qc.invalidateQueries({ queryKey: ["replenishment-suggestions"] });
  };

  const saveMeta = useMutation({
    mutationFn: () =>
      updateProduct(
        productId,
        {
          name: editName.trim(),
          preferredSpec: editSpec.trim() || null,
          unit: editUnit.trim() || null,
          propertyId: editPropertyId || null,
          locationId: editLocationId || null,
          taxonomyNodeId: editTaxonomyNodeId || null,
          brandId: editBrandId,
          minStockQty: editMinQty.trim() ? Number(editMinQty) : null,
          reorderQty: editReorderQty.trim() ? Number(editReorderQty) : null,
          manualCadenceDays: editCadenceDays.trim() ? Number(editCadenceDays) : null,
        },
        token,
      ),
    onSuccess: refreshAll,
  });

  const markMut = useMutation({
    mutationFn: (status: "low" | "out_of_stock" | "in_stock") =>
      markStockStatus(productId, status, staffNote.trim() || null, token),
    onSuccess: () => {
      setStaffNote("");
      refreshAll();
    },
  });

  const moveMut = useMutation({
    mutationFn: () => {
      const num = Number(moveDelta);
      const signed = moveReason === "consumption" ? -Math.abs(num) : num;
      return recordStockMovement(
        productId,
        {
          deltaQty: signed,
          reason: moveReason,
          countedQty: moveReason === "audit_count" ? Math.max(0, num) : null,
          notes: moveNotes.trim() || null,
        },
        token,
      );
    },
    onSuccess: () => {
      setMoveNotes("");
      refreshAll();
    },
  });

  const addVendorMut = useMutation({
    mutationFn: () =>
      addProductVendor(
        productId,
        {
          vendorId: supVendorId || null,
          vendorName: supName.trim() || null,
          buyUrl: supUrl.trim() || null,
          sku: supSku.trim() || null,
          unitPriceMinor: supPriceMinor.trim() ? Number(supPriceMinor) : null,
          currency: supPriceMinor.trim() ? "GBP" : null,
          isPreferred: supPreferred,
        },
        token,
      ),
    onSuccess: () => {
      setSupVendorId("");
      setSupName("");
      setSupUrl("");
      setSupSku("");
      setSupPriceMinor("");
      refreshAll();
    },
  });

  const preferVendorMut = useMutation({
    mutationFn: (v: { pvId: string; vendorId: string | null; vendorName: string | null; buyUrl: string | null; sku: string | null; unitPriceMinor: number | null; currency: string | null; leadTimeDays: number | null }) =>
      updateProductVendor(
        productId,
        v.pvId,
        {
          vendorId: v.vendorId,
          vendorName: v.vendorName,
          buyUrl: v.buyUrl,
          sku: v.sku,
          unitPriceMinor: v.unitPriceMinor,
          currency: v.currency,
          leadTimeDays: v.leadTimeDays,
          isPreferred: true,
        },
        token,
      ),
    onSuccess: refreshAll,
  });

  const delVendorMut = useMutation({
    mutationFn: (pvId: string) => deleteProductVendor(productId, pvId, token),
    onSuccess: refreshAll,
  });

  const attachDocMut = useMutation({
    mutationFn: () => linkProductDocument(productId, selectedDocId, "reference", token),
    onSuccess: () => {
      setSelectedDocId("");
      refreshAll();
    },
  });

  const detachDocMut = useMutation({
    mutationFn: (docId: string) => unlinkProductDocument(productId, docId, token),
    onSuccess: refreshAll,
  });

  const proposeListMut = useMutation({
    mutationFn: () => proposeProductListItem(productId, { note: staffNote.trim() || "Requested from product detail" }, token),
    onSuccess: refreshAll,
  });

  const purchaseMut = useMutation({
    mutationFn: () =>
      recordPurchaseEvent(
        productId,
        { purchasedOn: purchaseDate, quantity: Number(purchaseQty) || 1, sourceType: "manual" },
        token,
      ),
    onSuccess: refreshAll,
  });

  if (detailQ.isPending) {
    return (
      <section {...stylex.props(styles.panel)} aria-label="Product detail" data-testid="product-detail-drawer">
        <Loading />
      </section>
    );
  }

  if (detailQ.isError || !detailQ.data) {
    return (
      <section {...stylex.props(styles.panel)} aria-label="Product detail" data-testid="product-detail-drawer">
        <ErrorState error={detailQ.error} />
      </section>
    );
  }

  const { product, vendors, movements, documents, tasks, listItems, forecast } = detailQ.data;
  const availableLocations = locationsQ.data ?? [];
  const taxonomyNodes = taxNodesQ.data ?? [];
  const allDocs = docsQ.data ?? [];

  return (
    <section {...stylex.props(styles.panel)} aria-label={`Detail for ${product.name}`} data-testid="product-detail-drawer">
      <div {...stylex.props(styles.topBar)}>
        <div>
          <div {...stylex.props(styles.eyebrow)}>Supply detail · inventory & policy</div>
          <h2 {...stylex.props(styles.heading)}>{product.name}</h2>
          <div {...stylex.props(styles.sub)}>
            {[
              product.propertyName ?? "All properties",
              product.locationName ?? "Unassigned location",
              product.taxonomyNodeName ?? "Uncategorised",
              `On hand: ${product.currentQty ?? 0}${product.unit ? ` ${product.unit}` : ""}`,
            ].join(" · ")}
          </div>
        </div>
        <button type="button" {...stylex.props(styles.closeBtn)} onClick={onClose} aria-label="Close detail">
          <X size={13} /> Close
        </button>
      </div>

      {/* Quick Staff & Manager Stock Status + List Proposal Bar */}
      {canMarkStock && (
        <div {...stylex.props(styles.row)} data-testid="detail-stock-actions">
          <input
            {...stylex.props(styles.input)}
            aria-label="Stock status note"
            placeholder="Audit note (e.g. finished last bottle)…"
            value={staffNote}
            onChange={(e) => setStaffNote(e.target.value)}
          />
          <button
            type="button"
            {...stylex.props(styles.warnBtn)}
            disabled={markMut.isPending}
            onClick={() => markMut.mutate("low")}
            data-testid="detail-mark-low"
          >
            Mark low
          </button>
          <button
            type="button"
            {...stylex.props(styles.dangerBtn)}
            disabled={markMut.isPending}
            onClick={() => markMut.mutate("out_of_stock")}
            data-testid="detail-mark-out"
          >
            <Alert size={13} /> Out of stock
          </button>
          <button
            type="button"
            {...stylex.props(styles.ghostBtn)}
            disabled={proposeListMut.isPending}
            onClick={() => proposeListMut.mutate()}
            data-testid="detail-propose-list"
          >
            <Receipt size={13} /> Add to shopping list
          </button>
        </div>
      )}

      {/* Classification, Property, Location, Brand & Stock Policy */}
      <div {...stylex.props(styles.section)}>
        <div {...stylex.props(styles.sectionTitle)}>Classification, location & stock policy</div>
        {canManage ? (
          <>
            <div {...stylex.props(styles.grid2)}>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Product name</span>
                <input
                  {...stylex.props(styles.input)}
                  value={editName}
                  onChange={(e) => setEditName(e.target.value)}
                />
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Brand</span>
                <input
                  {...stylex.props(styles.input)}
                  placeholder="Search brand / alias…"
                  value={brandSearch}
                  onChange={(e) => {
                    setBrandSearch(e.target.value);
                    setEditBrandId(null);
                  }}
                />
                {(brandsQ.data ?? []).length > 0 && !editBrandId && (
                  <div {...stylex.props(styles.chipRow)}>
                    {(brandsQ.data ?? []).map((b) => (
                      <button
                        key={b.id}
                        type="button"
                        {...stylex.props(styles.suggestionChip)}
                        onClick={() => {
                          setBrandSearch(b.name);
                          setEditBrandId(b.id);
                        }}
                      >
                        {b.name}
                      </button>
                    ))}
                  </div>
                )}
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Preferred spec / model</span>
                <input
                  {...stylex.props(styles.input)}
                  value={editSpec}
                  onChange={(e) => setEditSpec(e.target.value)}
                />
                {(modelsQ.data ?? []).length > 0 && (
                  <div {...stylex.props(styles.chipRow)}>
                    {(modelsQ.data ?? []).map((m) => (
                      <button
                        key={m.id}
                        type="button"
                        {...stylex.props(styles.suggestionChip)}
                        onClick={() => setEditSpec(m.name)}
                      >
                        {m.name}
                      </button>
                    ))}
                  </div>
                )}
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Unit</span>
                <input
                  {...stylex.props(styles.input)}
                  value={editUnit}
                  onChange={(e) => setEditUnit(e.target.value)}
                />
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Property</span>
                <select
                  {...stylex.props(styles.input)}
                  aria-label="Product property"
                  value={editPropertyId}
                  onChange={(e) => {
                    setEditPropertyId(e.target.value);
                    setEditLocationId("");
                  }}
                >
                  <option value="">All / household</option>
                  {properties.map((pr) => (
                    <option key={pr.id} value={pr.id}>
                      {pr.name}
                    </option>
                  ))}
                </select>
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Location</span>
                <select
                  {...stylex.props(styles.input)}
                  aria-label="Product location"
                  value={editLocationId}
                  disabled={!editPropertyId}
                  onChange={(e) => setEditLocationId(e.target.value)}
                >
                  <option value="">Unassigned</option>
                  {availableLocations.map((loc) => (
                    <option key={loc.id} value={loc.id}>
                      {loc.name}
                    </option>
                  ))}
                </select>
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Taxonomy classification</span>
                <select
                  {...stylex.props(styles.input)}
                  aria-label="Product taxonomy"
                  value={editTaxonomyNodeId}
                  onChange={(e) => setEditTaxonomyNodeId(e.target.value)}
                >
                  <option value="">Uncategorised</option>
                  {taxonomyNodes.map((n) => (
                    <option key={n.id} value={n.id}>
                      {n.name}
                    </option>
                  ))}
                </select>
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Min stock threshold</span>
                <input
                  type="number"
                  min={0}
                  {...stylex.props(styles.input)}
                  value={editMinQty}
                  onChange={(e) => setEditMinQty(e.target.value)}
                />
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Reorder quantity</span>
                <input
                  type="number"
                  min={1}
                  {...stylex.props(styles.input)}
                  value={editReorderQty}
                  onChange={(e) => setEditReorderQty(e.target.value)}
                />
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Fallback cadence (days)</span>
                <input
                  type="number"
                  min={1}
                  {...stylex.props(styles.input)}
                  value={editCadenceDays}
                  onChange={(e) => setEditCadenceDays(e.target.value)}
                />
              </label>
            </div>
            <div {...stylex.props(styles.row)}>
              <button
                type="button"
                {...stylex.props(styles.primaryBtn)}
                disabled={!editName.trim() || saveMeta.isPending}
                onClick={() => saveMeta.mutate()}
                data-testid="save-product-detail"
              >
                <Check size={13} /> Save policy & classification
              </button>
            </div>
          </>
        ) : (
          <div {...stylex.props(styles.muted)}>
            Min threshold: {product.minStockQty ?? "—"} · Reorder qty: {product.reorderQty ?? "—"} · Preferred supplier:{" "}
            {product.vendor ?? "—"}
          </div>
        )}
      </div>

      {/* Preferred Suppliers (product_vendors CRUD) */}
      <div {...stylex.props(styles.section)} data-testid="product-vendors-section">
        <div {...stylex.props(styles.sectionTitle)}>Preferred & alternate suppliers ({vendors.length})</div>
        {vendors.length === 0 ? (
          <div {...stylex.props(styles.muted)}>No suppliers linked yet.</div>
        ) : (
          vendors.map((v) => (
            <div key={v.id} {...stylex.props(styles.listItem)} data-testid={`product-vendor-${v.id}`}>
              <div>
                <strong>{v.vendorName ?? "Supplier"}</strong>{" "}
                {v.isPreferred && (
                  <Pill>
                    <StarFill size={10} /> Preferred
                  </Pill>
                )}
                <div {...stylex.props(styles.muted)}>
                  {[
                    v.sku ? `SKU ${v.sku}` : null,
                    v.unitPriceMinor != null ? `${(v.unitPriceMinor / 100).toFixed(2)} ${v.currency ?? "GBP"}` : null,
                    v.leadTimeDays != null ? `${v.leadTimeDays}d lead` : null,
                  ]
                    .filter(Boolean)
                    .join(" · ")}
                </div>
              </div>
              <div {...stylex.props(styles.row)}>
                {v.buyUrl && (
                  <a href={v.buyUrl} target="_blank" rel="noreferrer" {...stylex.props(styles.link)}>
                    Buy <External size={11} />
                  </a>
                )}
                {canManage && !v.isPreferred && (
                  <button
                    type="button"
                    {...stylex.props(styles.ghostBtn)}
                    onClick={() =>
                      preferVendorMut.mutate({
                        pvId: v.id,
                        vendorId: v.vendorId,
                        vendorName: v.vendorName,
                        buyUrl: v.buyUrl,
                        sku: v.sku,
                        unitPriceMinor: v.unitPriceMinor,
                        currency: v.currency,
                        leadTimeDays: v.leadTimeDays,
                      })
                    }
                    data-testid={`prefer-vendor-${v.id}`}
                  >
                    Make preferred
                  </button>
                )}
                {canManage && (
                  <button
                    type="button"
                    {...stylex.props(styles.ghostBtn)}
                    aria-label={`Remove supplier ${v.vendorName ?? v.id}`}
                    onClick={() => delVendorMut.mutate(v.id)}
                    data-testid={`delete-vendor-${v.id}`}
                  >
                    <Trash size={12} />
                  </button>
                )}
              </div>
            </div>
          ))
        )}

        {canManage && (
          <div {...stylex.props(styles.row)}>
            {(vendorsQ.data ?? []).length > 0 && (
              <select
                {...stylex.props(styles.input)}
                aria-label="Directory vendor"
                value={supVendorId}
                onChange={(e) => setSupVendorId(e.target.value)}
              >
                <option value="">Directory vendor (optional)…</option>
                {(vendorsQ.data ?? []).map((vd) => (
                  <option key={vd.id} value={vd.id}>
                    {vd.name}
                  </option>
                ))}
              </select>
            )}
            <input
              {...stylex.props(styles.input)}
              aria-label="Supplier name"
              placeholder="Supplier name…"
              value={supName}
              onChange={(e) => setSupName(e.target.value)}
            />
            <input
              {...stylex.props(styles.input)}
              aria-label="Buy URL"
              placeholder="https://… buy link"
              value={supUrl}
              onChange={(e) => setSupUrl(e.target.value)}
            />
            <input
              {...stylex.props(styles.input)}
              aria-label="Supplier SKU"
              placeholder="SKU"
              value={supSku}
              onChange={(e) => setSupSku(e.target.value)}
            />
            <input
              type="number"
              min={0}
              {...stylex.props(styles.input)}
              aria-label="Unit price (pence)"
              placeholder="Price (minor)"
              value={supPriceMinor}
              onChange={(e) => setSupPriceMinor(e.target.value)}
            />
            <label {...stylex.props(styles.row)}>
              <input
                type="checkbox"
                checked={supPreferred}
                onChange={(e) => setSupPreferred(e.target.checked)}
              />
              <span {...stylex.props(styles.muted)}>Preferred</span>
            </label>
            <button
              type="button"
              {...stylex.props(styles.ghostBtn)}
              disabled={(!supVendorId && !supName.trim()) || addVendorMut.isPending}
              onClick={() => addVendorMut.mutate()}
              data-testid="add-supplier-btn"
            >
              <Plus size={12} /> Add supplier
            </button>
          </div>
        )}
      </div>

      {/* Immutable Stock Movement Ledger */}
      <div {...stylex.props(styles.section)} data-testid="stock-movements-section">
        <div {...stylex.props(styles.sectionTitle)}>Immutable stock movement ledger ({movements.length})</div>
        {canManage && (
          <div {...stylex.props(styles.row)}>
            <select
              {...stylex.props(styles.input)}
              aria-label="Movement reason"
              value={moveReason}
              onChange={(e) => setMoveReason(e.target.value as RecordMovementInput["reason"])}
            >
              <option value="restock">Restock (+)</option>
              <option value="consumption">Consumption (-)</option>
              <option value="adjustment">Adjustment (+/-)</option>
              <option value="audit_count">Audit count (=)</option>
            </select>
            <input
              type="number"
              aria-label="Movement quantity"
              {...stylex.props(styles.input)}
              value={moveDelta}
              onChange={(e) => setMoveDelta(e.target.value)}
            />
            <input
              {...stylex.props(styles.input)}
              aria-label="Movement notes"
              placeholder="Reason / batch note…"
              value={moveNotes}
              onChange={(e) => setMoveNotes(e.target.value)}
            />
            <button
              type="button"
              {...stylex.props(styles.primaryBtn)}
              disabled={!moveDelta.trim() || moveMut.isPending}
              onClick={() => moveMut.mutate()}
              data-testid="record-movement-btn"
            >
              Record movement
            </button>
          </div>
        )}

        {movements.length === 0 ? (
          <div {...stylex.props(styles.muted)}>No stock movements recorded yet.</div>
        ) : (
          movements.map((m) => (
            <div key={m.id} {...stylex.props(styles.listItem)} data-testid="movement-row">
              <div>
                <strong {...stylex.props(styles.mono)}>
                  {m.deltaQty > 0 ? `+${m.deltaQty}` : String(m.deltaQty)} → {m.resultingQty}
                </strong>{" "}
                <Pill>{m.reason.replace(/_/g, " ")}</Pill>{" "}
                <span {...stylex.props(styles.muted)}>
                  ({m.previousStatus ?? "—"} → {m.resultingStatus})
                </span>
                {m.notes && <div {...stylex.props(styles.muted)}>{m.notes}</div>}
              </div>
              <div {...stylex.props(styles.muted)}>
                {m.actorName ?? "Household"} · {m.createdAt.slice(0, 10)}
              </div>
            </div>
          ))
        )}
      </div>

      {/* Persisted Replenishment Cadence & Purchase History */}
      <div {...stylex.props(styles.section)} data-testid="detail-forecast-section">
        <div {...stylex.props(styles.sectionTitle)}>Persisted replenishment cadence</div>
        <div {...stylex.props(styles.listItem)}>
          <div>
            <div>
              <strong>
                {forecast.cadenceDays != null ? `Every ${forecast.cadenceDays} days` : "Cadence pending"}
              </strong>
              {forecast.predictedDueOn ? ` · Next due ${forecast.predictedDueOn}` : ""}
            </div>
            <div {...stylex.props(styles.muted)}>
              {forecast.evidence.explanation ?? "Derived strictly from this household's purchase history."}
            </div>
          </div>
          <Pill tone={forecast.dueSoon ? "warn" : "default"}>
            {Math.round(forecast.confidence * 100)}% confidence
          </Pill>
        </div>
        {canManage && (
          <div {...stylex.props(styles.row)}>
            <input
              type="date"
              aria-label="Purchase date"
              {...stylex.props(styles.input)}
              value={purchaseDate}
              onChange={(e) => setPurchaseDate(e.target.value)}
            />
            <input
              type="number"
              min={1}
              aria-label="Purchased quantity"
              {...stylex.props(styles.input)}
              value={purchaseQty}
              onChange={(e) => setPurchaseQty(e.target.value)}
            />
            <button
              type="button"
              {...stylex.props(styles.ghostBtn)}
              disabled={purchaseMut.isPending}
              onClick={() => purchaseMut.mutate()}
              data-testid="record-purchase-btn"
            >
              <Plus size={12} /> Log purchase event
            </button>
          </div>
        )}
      </div>

      {/* Navigable Relationships: Shopping Lists, Tasks & Documents */}
      <div {...stylex.props(styles.section)} data-testid="product-links-section">
        <div {...stylex.props(styles.sectionTitle)}>
          <Receipt size={14} /> Linked shopping-list items ({listItems.length})
        </div>
        {listItems.length === 0 ? (
          <div {...stylex.props(styles.muted)}>
            Not currently on a shopping list. <SafeNavLink to="/lists">Open Shopping Lists</SafeNavLink>
          </div>
        ) : (
          listItems.map((li) => (
            <div key={li.id} {...stylex.props(styles.listItem)}>
              <span>
                <strong>{li.name}</strong> × {li.qty} · <Pill>{li.status}</Pill>
              </span>
              <SafeNavLink to="/lists" testId={`nav-list-${li.listId}`}>
                {li.listName} <External size={11} />
              </SafeNavLink>
            </div>
          ))
        )}

        <div {...stylex.props(styles.sectionTitle)}>
          <Tasks size={14} /> Linked tasks ({tasks.length})
        </div>
        {tasks.length === 0 ? (
          <div {...stylex.props(styles.muted)}>
            No linked tasks. <SafeNavLink to="/tasks">Open Tasks</SafeNavLink>
          </div>
        ) : (
          tasks.map((t) => (
            <div key={t.id} {...stylex.props(styles.listItem)}>
              <span>
                {t.title} · <Pill>{t.status}</Pill>
              </span>
              <SafeNavLink to="/tasks">
                Tasks <External size={11} />
              </SafeNavLink>
            </div>
          ))
        )}

        <div {...stylex.props(styles.sectionTitle)}>
          <Documents size={14} /> Attached documents ({documents.length})
        </div>
        {documents.map((d) => (
          <div key={d.id} {...stylex.props(styles.listItem)} data-testid={`attached-doc-${d.id}`}>
            <span>
              {d.name} <span {...stylex.props(styles.muted)}>({d.category})</span>
            </span>
            <div {...stylex.props(styles.row)}>
              <SafeNavLink to="/documents">
                Documents <External size={11} />
              </SafeNavLink>
              {canManage && (
                <button
                  type="button"
                  {...stylex.props(styles.ghostBtn)}
                  onClick={() => detachDocMut.mutate(d.id)}
                  aria-label={`Detach ${d.name}`}
                >
                  <X size={12} />
                </button>
              )}
            </div>
          </div>
        ))}
        {canManage && allDocs.length > 0 && (
          <div {...stylex.props(styles.row)}>
            <select
              {...stylex.props(styles.input)}
              aria-label="Attach document"
              value={selectedDocId}
              onChange={(e) => setSelectedDocId(e.target.value)}
            >
              <option value="">Attach household document…</option>
              {allDocs.map((d) => (
                <option key={d.id} value={d.id}>
                  {d.name}
                </option>
              ))}
            </select>
            <button
              type="button"
              {...stylex.props(styles.ghostBtn)}
              disabled={!selectedDocId || attachDocMut.isPending}
              onClick={() => attachDocMut.mutate()}
              data-testid="attach-doc-btn"
            >
              Attach
            </button>
          </div>
        )}
      </div>
    </section>
  );
}
