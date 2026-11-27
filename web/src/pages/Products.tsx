import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Card, CardHeader, CardTitle, CardRow } from "../components/Card";
import { Pill } from "../components/Pill";
import { Plus, Alert, External, Filter, Refresh } from "../components/icons";
import {
  createProduct,
  listProducts,
  listReplenishmentSuggestions,
  markStockStatus,
  reviewReplenishmentSuggestion,
  runReplenishmentScan,
  setStock,
  type Product,
  type ReviewSuggestionInput,
  type StockStatus,
} from "../services/products";
import { listProperties } from "../services/properties";
import { listLocations } from "../services/locations";
import { useAuth } from "../state/AuthContext";
import { Loading, EmptyState, ErrorState } from "../components/states";
import { ReplenishmentPanel } from "../features/products/ReplenishmentPanel";
import { ProductDetailDrawer } from "../features/products/ProductDetailDrawer";

// F35/F36 + M4 (#18, #22) — Supplies: property/location/stock filter rail, predictive replenishment
// review panel (never auto-purchasing), Staff-scoped low/out controls, and rich Product Detail drawer.
const STOCK_SEG: { value: "in_stock" | "low" | "out_of_stock"; label: string }[] = [
  { value: "in_stock", label: "In stock" },
  { value: "low", label: "Low" },
  { value: "out_of_stock", label: "Out" },
];

const normalizeUiStock = (s: StockStatus): "in_stock" | "low" | "out_of_stock" =>
  s === "out" ? "out_of_stock" : s;

const tone = (s: StockStatus): "danger" | "warn" | "default" =>
  s === "out" || s === "out_of_stock" ? "danger" : s === "low" ? "warn" : "default";

const chipLabel = (s: StockStatus) =>
  s === "out" || s === "out_of_stock" ? "out" : s === "low" ? "low" : "in stock";

const styles = stylex.create({
  header: {
    display: "flex",
    alignItems: "flex-end",
    justifyContent: "space-between",
    gap: "16px",
    flexWrap: "wrap",
    marginBottom: "20px",
  },
  eyebrow: {
    fontSize: "11px",
    letterSpacing: "0.08em",
    textTransform: "uppercase",
    color: colors.ink3,
    marginBottom: "8px",
    fontWeight: 600,
  },
  title: { fontSize: "30px", fontWeight: 600, letterSpacing: "-0.02em", color: colors.ink },
  desc: { color: colors.ink3, marginTop: "6px", fontSize: "14px" },
  add: { display: "flex", gap: "8px", flexWrap: "wrap", alignItems: "center" },
  input: {
    padding: "8px 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "13.5px",
    width: "180px",
  },
  select: {
    padding: "7px 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink,
    fontSize: "13px",
  },
  btn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "6px",
    padding: "8px 14px",
    borderRadius: radius.sm,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    cursor: "pointer",
    fontSize: "13px",
  },
  filterRail: {
    display: "flex",
    alignItems: "center",
    gap: "10px",
    flexWrap: "wrap",
    padding: "10px 14px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    marginBottom: "16px",
  },
  filterLabel: {
    display: "inline-flex",
    alignItems: "center",
    gap: "6px",
    fontSize: "12px",
    fontWeight: 600,
    color: colors.ink3,
    textTransform: "uppercase",
    letterSpacing: "0.06em",
  },
  reorder: {
    display: "flex",
    alignItems: "center",
    gap: "8px",
    padding: "10px 14px",
    borderRadius: radius.sm,
    backgroundColor: colors.warnSoft,
    color: colors.warn,
    fontSize: "13px",
    marginBottom: "16px",
    fontWeight: 500,
  },
  grow: { flex: 1, minWidth: 0 },
  nameBtn: {
    border: 0,
    padding: 0,
    backgroundColor: "transparent",
    color: colors.ink,
    fontWeight: 500,
    fontSize: "14px",
    cursor: "pointer",
    textAlign: "left",
  },
  sub: { fontSize: "12px", color: colors.ink3, marginTop: "2px" },
  actions: { display: "flex", alignItems: "center", gap: "8px", flexWrap: "wrap" },
  buy: {
    display: "inline-flex",
    alignItems: "center",
    gap: "4px",
    fontSize: "12.5px",
    color: colors.accent,
    textDecoration: "none",
  },
  seg: { display: "inline-flex", borderRadius: radius.sm, border: `1px solid ${colors.line}`, overflow: "hidden" },
  segBtn: {
    padding: "5px 10px",
    border: 0,
    borderLeft: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink3,
    cursor: "pointer",
    fontSize: "12px",
  },
  segFirst: { borderLeft: 0 },
  segActive: { backgroundColor: colors.accent, color: colors.accentInk },
  staffBtn: {
    padding: "5px 9px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.lineStrong}`,
    backgroundColor: colors.bgElev,
    color: colors.ink2,
    cursor: "pointer",
    fontSize: "11.5px",
  },
});

export function Products() {
  const { token, role } = useAuth();
  const qc = useQueryClient();

  // Filter rail state
  const [propertyFilter, setPropertyFilter] = useState<string>("");
  const [locationFilter, setLocationFilter] = useState<string>("");
  const [statusFilter, setStatusFilter] = useState<string>("");
  const [searchQ, setSearchQ] = useState<string>("");

  // New supply state
  const [name, setName] = useState("");
  const [spec, setSpec] = useState("");
  const [unit, setUnit] = useState("");

  // Selected product detail & replenishment status tab
  const [selectedProductId, setSelectedProductId] = useState<string | null>(null);
  const [suggestionStatus, setSuggestionStatus] = useState<string>("pending");

  const canManage = role != null && role !== "staff";
  const isStaff = role === "staff";
  const canMarkStock = role != null;

  const hasFilters = Boolean(propertyFilter || locationFilter || statusFilter || searchQ.trim());
  const products = useQuery({
    queryKey: ["products", token, propertyFilter, locationFilter, statusFilter, searchQ],
    queryFn: () =>
      hasFilters
        ? listProducts(token, {
            propertyId: propertyFilter || null,
            locationId: locationFilter || null,
            stockStatus: statusFilter || null,
            q: searchQ || null,
          })
        : listProducts(token),
  });

  const propertiesQ = useQuery({
    queryKey: ["properties-filter", token],
    queryFn: () => listProperties(token).catch(() => []),
    enabled: Boolean(token),
  });

  const locationsQ = useQuery({
    queryKey: ["locations-filter", propertyFilter, token],
    queryFn: () => listLocations(propertyFilter, token).catch(() => []),
    enabled: Boolean(token && propertyFilter),
  });

  const suggestionsQ = useQuery({
    queryKey: ["replenishment-suggestions", token, suggestionStatus],
    queryFn: () => listReplenishmentSuggestions(token, suggestionStatus).catch(() => []),
    enabled: Boolean(token),
  });

  const invalidateAll = () => {
    void qc.invalidateQueries({ queryKey: ["products"] });
    void qc.invalidateQueries({ queryKey: ["replenishment-suggestions"] });
    if (selectedProductId) {
      void qc.invalidateQueries({ queryKey: ["product-detail", selectedProductId] });
    }
  };

  const add = useMutation({
    mutationFn: () =>
      createProduct(
        name.trim(),
        spec.trim() || null,
        unit.trim() || null,
        token,
        propertyFilter ? { propertyId: propertyFilter } : undefined,
      ),
    onSuccess: () => {
      setName("");
      setSpec("");
      setUnit("");
      invalidateAll();
    },
  });

  const stock = useMutation({
    mutationFn: (v: { id: string; status: Product["stockStatus"] }) => setStock(v.id, v.status, token),
    onSuccess: invalidateAll,
  });

  const staffMark = useMutation({
    mutationFn: (v: { id: string; status: "low" | "out_of_stock" }) =>
      markStockStatus(v.id, v.status, null, token),
    onSuccess: invalidateAll,
  });

  const scanMut = useMutation({
    mutationFn: () => runReplenishmentScan(token, 7),
    onSuccess: invalidateAll,
  });

  const reviewMut = useMutation({
    mutationFn: (v: { id: string; input: ReviewSuggestionInput }) =>
      reviewReplenishmentSuggestion(v.id, v.input, token),
    onSuccess: invalidateAll,
  });

  const items = products.data ?? [];
  const reorderCount = items.filter((p) => p.needsReorder).length;
  const properties = propertiesQ.data ?? [];
  const locations = locationsQ.data ?? [];
  const suggestions = suggestionsQ.data ?? [];

  return (
    <div>
      <header {...stylex.props(styles.header)}>
        <div>
          <div {...stylex.props(styles.eyebrow)}>Operations · supplies</div>
          <h1 {...stylex.props(styles.title)}>Supplies</h1>
          <div {...stylex.props(styles.desc)}>
            The consumables the household keeps in stock — classification, preferred suppliers, stock ledger &
            predictive replenishment.
          </div>
        </div>
        {canManage && (
          <div {...stylex.props(styles.add)}>
            <input
              {...stylex.props(styles.input)}
              aria-label="New supply"
              placeholder="New supply…"
              value={name}
              onChange={(e) => setName(e.target.value)}
            />
            <input
              {...stylex.props(styles.input)}
              aria-label="Preferred spec"
              placeholder="Spec (optional)…"
              value={spec}
              onChange={(e) => setSpec(e.target.value)}
            />
            <input
              {...stylex.props(styles.input)}
              aria-label="Supply unit"
              placeholder="Unit (box, bottle)…"
              value={unit}
              onChange={(e) => setUnit(e.target.value)}
            />
            <button
              type="button"
              {...stylex.props(styles.btn)}
              disabled={!name.trim() || add.isPending}
              onClick={() => add.mutate()}
            >
              <Plus size={14} /> Add
            </button>
          </div>
        )}
      </header>

      {/* Tenant-scoped Property / Location / Stock-Status Filter Rail */}
      <div {...stylex.props(styles.filterRail)} role="region" aria-label="Supply filters" data-testid="product-filter-rail">
        <span {...stylex.props(styles.filterLabel)}>
          <Filter size={13} /> Scope
        </span>
        <select
          {...stylex.props(styles.select)}
          aria-label="Filter by property"
          value={propertyFilter}
          onChange={(e) => {
            setPropertyFilter(e.target.value);
            setLocationFilter("");
          }}
        >
          <option value="">All properties</option>
          {properties.map((pr) => (
            <option key={pr.id} value={pr.id}>
              {pr.name}
            </option>
          ))}
        </select>

        <select
          {...stylex.props(styles.select)}
          aria-label="Filter by location"
          value={locationFilter}
          disabled={!propertyFilter}
          onChange={(e) => setLocationFilter(e.target.value)}
        >
          <option value="">All locations</option>
          {locations.map((loc) => (
            <option key={loc.id} value={loc.id}>
              {loc.name}
            </option>
          ))}
        </select>

        <select
          {...stylex.props(styles.select)}
          aria-label="Filter by stock status"
          value={statusFilter}
          onChange={(e) => setStatusFilter(e.target.value)}
        >
          <option value="">All stock states</option>
          <option value="in_stock">In stock</option>
          <option value="low">Low</option>
          <option value="out_of_stock">Out of stock</option>
        </select>

        <input
          {...stylex.props(styles.input)}
          aria-label="Search supplies"
          placeholder="Filter shelf…"
          value={searchQ}
          onChange={(e) => setSearchQ(e.target.value)}
        />
      </div>

      {reorderCount > 0 && (
        <div {...stylex.props(styles.reorder)} role="status" data-testid="reorder-banner">
          <Refresh size={14} /> {reorderCount} {reorderCount === 1 ? "item needs" : "items need"} reordering
        </div>
      )}

      {/* Predictive Replenishment Review Panel */}
      <ReplenishmentPanel
        suggestions={suggestions}
        statusFilter={suggestionStatus}
        onStatusFilterChange={setSuggestionStatus}
        canManage={canManage}
        isScanning={scanMut.isPending}
        isReviewing={reviewMut.isPending}
        onRunScan={() => scanMut.mutate()}
        onReview={(id, input) => reviewMut.mutate({ id, input })}
        onInspectProduct={(pid) => setSelectedProductId(pid)}
      />

      <Card>
        <CardHeader>
          <CardTitle>Shelf · {items.length}</CardTitle>
        </CardHeader>
        {products.isPending ? (
          <Loading />
        ) : products.isError ? (
          <ErrorState error={products.error} />
        ) : items.length === 0 ? (
          <EmptyState title="No supplies">Add a consumable to keep stocked.</EmptyState>
        ) : (
          items.map((p) => {
            const uiStatus = normalizeUiStock(p.stockStatus);
            return (
              <CardRow key={p.id}>
                <div {...stylex.props(styles.grow)}>
                  <button
                    type="button"
                    {...stylex.props(styles.nameBtn)}
                    data-testid="product-row"
                    onClick={() => setSelectedProductId(p.id)}
                  >
                    {p.name}
                  </button>
                  <div {...stylex.props(styles.sub)}>
                    {[
                      p.preferredSpec,
                      p.unit,
                      p.vendor,
                      p.propertyName,
                      p.locationName,
                      p.taxonomyNodeName,
                    ]
                      .filter(Boolean)
                      .join(" · ") || "No preferred spec"}
                  </div>
                </div>
                <div {...stylex.props(styles.actions)}>
                  {p.needsReorder && p.buyUrl && (
                    <a
                      {...stylex.props(styles.buy)}
                      href={p.buyUrl}
                      target="_blank"
                      rel="noreferrer"
                      aria-label={`Buy ${p.name}`}
                    >
                      Buy <External size={11} />
                    </a>
                  )}

                  {canManage ? (
                    <div {...stylex.props(styles.seg)} role="group" aria-label={`Set stock for ${p.name}`}>
                      {STOCK_SEG.map((s, i) => (
                        <button
                          key={s.value}
                          type="button"
                          aria-pressed={uiStatus === s.value}
                          disabled={stock.isPending}
                          {...stylex.props(
                            styles.segBtn,
                            i === 0 && styles.segFirst,
                            uiStatus === s.value && styles.segActive,
                          )}
                          onClick={() => uiStatus !== s.value && stock.mutate({ id: p.id, status: s.value })}
                        >
                          {s.label}
                        </button>
                      ))}
                    </div>
                  ) : (
                    <>
                      <Pill tone={tone(p.stockStatus)}>
                        {(p.stockStatus === "out" || p.stockStatus === "out_of_stock") && <Alert size={11} />}
                        {chipLabel(p.stockStatus)}
                      </Pill>
                      {isStaff && (
                        <>
                          <button
                            type="button"
                            {...stylex.props(styles.staffBtn)}
                            disabled={staffMark.isPending || uiStatus === "low"}
                            onClick={() => staffMark.mutate({ id: p.id, status: "low" })}
                            data-testid={`staff-mark-low-${p.id}`}
                          >
                            Mark low
                          </button>
                          <button
                            type="button"
                            {...stylex.props(styles.staffBtn)}
                            disabled={staffMark.isPending || uiStatus === "out_of_stock"}
                            onClick={() => staffMark.mutate({ id: p.id, status: "out_of_stock" })}
                            data-testid={`staff-mark-out-${p.id}`}
                          >
                            Out of stock
                          </button>
                        </>
                      )}
                    </>
                  )}
                </div>
              </CardRow>
            );
          })
        )}
      </Card>

      {selectedProductId && (
        <ProductDetailDrawer
          productId={selectedProductId}
          token={token}
          canManage={canManage}
          canMarkStock={canMarkStock}
          properties={properties}
          onClose={() => setSelectedProductId(null)}
        />
      )}
    </div>
  );
}
