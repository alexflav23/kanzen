import * as stylex from "@stylexjs/stylex";
import { useRef, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, fonts, radius } from "../styles/tokens.stylex";
import { Pill, type PillTone } from "./Pill";
import { Edit, External, Image as ImageIcon, Pin, Trash, Vehicle } from "./icons";
import { Lightbox } from "./Lightbox";
import { editAsset, setHeroPhoto, type AssetView } from "../services/assets";
import { documentsFor, removePhoto, uploadAndLink, type LinkedDoc } from "../services/documents";
import { useAuth } from "../state/AuthContext";

export const VEHICLE_ANGLES = [
  { role: "interior", label: "Interior" },
  { role: "rear_3_4", label: "Rear 3/4" },
  { role: "wheels", label: "Wheels" },
  { role: "reg_vin", label: "Reg + VIN" },
] as const;

const styles = stylex.create({
  card: {
    border: `1px solid ${colors.line}`,
    borderRadius: radius.lg,
    backgroundColor: colors.bgElev,
    padding: 0,
    overflow: "hidden",
  },
  grid: {
    display: "grid",
    gridTemplateColumns: "minmax(0, 460px) minmax(0, 1fr)",
    "@media (max-width: 1120px)": { gridTemplateColumns: "1fr" },
  },
  gallery: {
    padding: "20px",
    backgroundColor: colors.bgSunken,
    borderRight: `1px solid ${colors.line}`,
    "@media (max-width: 1120px)": {
      borderRightWidth: 0,
      borderBottom: `1px solid ${colors.line}`,
    },
  },
  heroWrap: { height: "288px", marginBottom: "8px" },
  anglesGrid: { display: "grid", gridTemplateColumns: "repeat(4, 1fr)", gap: "8px" },
  angleWrap: { height: "72px" },
  slot: {
    position: "relative",
    width: "100%",
    height: "100%",
    overflow: "hidden",
    backgroundColor: colors.bg,
    border: `1.5px dashed ${colors.lineStrong}`,
    transition: "border-color .15s ease, background-color .15s ease",
  },
  slotFilled: { borderStyle: "solid", borderWidth: "1px", borderColor: colors.line },
  slotOver: { borderColor: colors.accent, backgroundColor: colors.accentSoft },
  slotHeroRadius: { borderRadius: "12px" },
  slotAngleRadius: { borderRadius: "9px" },
  slotEmptyBtn: {
    width: "100%",
    height: "100%",
    border: 0,
    backgroundColor: "transparent",
    color: colors.ink3,
    cursor: "pointer",
    display: "flex",
    flexDirection: "column",
    alignItems: "center",
    justifyContent: "center",
    gap: "4px",
    padding: "8px",
    textAlign: "center",
  },
  slotTitle: { fontSize: "13px", fontWeight: 500, color: colors.ink2, lineHeight: 1.25 },
  slotTitleCompact: { fontSize: "11.5px", fontWeight: 500, color: colors.ink2, lineHeight: 1.2 },
  slotBrowse: { fontSize: "11.5px", color: colors.ink3 },
  slotBrowseCompact: { fontSize: "10.5px", color: colors.ink3 },
  slotBrowseLink: { textDecoration: "underline" },
  slotImgBtn: {
    display: "block",
    width: "100%",
    height: "100%",
    padding: 0,
    border: 0,
    backgroundColor: "transparent",
    cursor: "zoom-in",
  },
  slotImg: { width: "100%", height: "100%", objectFit: "cover", display: "block" },
  removeBtn: {
    position: "absolute",
    top: "6px",
    right: "6px",
    width: "24px",
    height: "24px",
    borderRadius: "999px",
    border: 0,
    backgroundColor: colors.scrim,
    color: "#fff",
    cursor: "pointer",
    display: "inline-grid",
    placeItems: "center",
    opacity: 0,
    transition: "opacity .12s ease",
  },
  hiddenInput: {
    position: "absolute",
    width: "1px",
    height: "1px",
    padding: 0,
    margin: "-1px",
    overflow: "hidden",
    clip: "rect(0 0 0 0)",
    whiteSpace: "nowrap",
    border: 0,
  },
  details: { padding: "26px 32px", display: "flex", flexDirection: "column" },
  topRow: { display: "flex", alignItems: "center", gap: "8px", marginBottom: "14px" },
  spacer: { flex: 1 },
  iconBtn: {
    width: "30px",
    height: "30px",
    borderRadius: "8px",
    border: 0,
    backgroundColor: "transparent",
    color: colors.ink3,
    cursor: "pointer",
    display: "inline-grid",
    placeItems: "center",
    ":hover": { backgroundColor: colors.bgSunken, color: colors.ink },
  },
  titleBtn: {
    appearance: "none",
    border: 0,
    padding: 0,
    backgroundColor: "transparent",
    textAlign: "left",
    cursor: "pointer",
    fontSize: "27px",
    fontWeight: 600,
    letterSpacing: "-0.02em",
    lineHeight: 1.15,
    color: colors.ink,
    ":hover": { color: colors.accent },
  },
  subRow: {
    display: "flex",
    alignItems: "center",
    gap: "8px",
    flexWrap: "wrap",
    marginTop: "5px",
    marginBottom: "24px",
    color: colors.ink3,
    fontSize: "14px",
  },
  dotSep: {
    width: "3px",
    height: "3px",
    borderRadius: "999px",
    backgroundColor: colors.ink4,
    display: "inline-block",
  },
  regMono: { fontFamily: fonts.mono, color: colors.ink2, letterSpacing: "0.04em", fontSize: "13.5px" },
  eyebrow: {
    fontSize: "11px",
    letterSpacing: "0.08em",
    textTransform: "uppercase",
    color: colors.ink3,
    fontWeight: 600,
    marginBottom: "12px",
  },
  dateStack: { display: "flex", flexDirection: "column", gap: "8px" },
  dateRow: {
    display: "flex",
    alignItems: "center",
    gap: "12px",
    padding: "11px 14px",
    backgroundColor: colors.bgSunken,
    borderRadius: radius.md,
  },
  dateKey: { width: "96px", fontSize: "12.5px", color: colors.ink3, flexShrink: 0 },
  dateVal: { flex: 1, fontSize: "13.5px", fontWeight: 500, color: colors.ink },
  dateValMuted: { color: colors.ink4, fontWeight: 400 },
  pillDot: { width: "6px", height: "6px", borderRadius: "999px", backgroundColor: "currentColor", display: "inline-block" },
  // edit modal
  overlay: { position: "fixed", inset: 0, backgroundColor: "rgba(0,0,0,0.4)", display: "grid", placeItems: "center", zIndex: 50 },
  modal: { width: "460px", maxHeight: "88vh", overflowY: "auto", backgroundColor: colors.bgElev, borderRadius: radius.lg, border: `1px solid ${colors.line}`, padding: "26px" },
  modalTitle: { fontSize: "18px", fontWeight: 600, marginBottom: "18px", color: colors.ink },
  field: { display: "block", marginBottom: "12px" },
  two: { display: "grid", gridTemplateColumns: "1fr 1fr", gap: "10px" },
  label: { display: "block", fontSize: "12px", color: colors.ink3, marginBottom: "5px" },
  control: { width: "100%", padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13.5px", boxSizing: "border-box" },
  actions: { display: "flex", justifyContent: "flex-end", gap: "10px", marginTop: "20px" },
  ghost: { padding: "8px 16px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "13px" },
  primary: { padding: "8px 16px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px" },
});

const hoverReveal = stylex.create({
  group: {
    ":hover > [data-role='remove']": { opacity: 1 },
    ":focus-within > [data-role='remove']": { opacity: 1 },
  },
});

export function vehicleKeyDate(raw: unknown): { label: string; muted: boolean; tag: string | null; tone: PillTone } {
  if (typeof raw !== "string" || !raw || raw === "—") {
    return { label: "Not on file", muted: true, tag: null, tone: "default" };
  }
  const parsed = new Date(raw.includes("T") ? raw : `${raw}T00:00:00`);
  if (Number.isNaN(parsed.getTime())) {
    return { label: "Not on file", muted: true, tag: null, tone: "default" };
  }
  const now = new Date();
  const todayMidnight = new Date(now.getFullYear(), now.getMonth(), now.getDate());
  const days = Math.round((parsed.getTime() - todayMidnight.getTime()) / 86_400_000);
  const when = parsed.toLocaleDateString("en-GB", { day: "numeric", month: "short", year: "numeric" });
  if (days < 0) return { label: when, muted: false, tag: "Expired", tone: "warn" };
  if (days <= 60) return { label: when, muted: false, tag: `Due in ${days}d`, tone: "warn" };
  return { label: when, muted: false, tag: "Valid", tone: "positive" };
}

function PhotoSlot({
  placeholder,
  imageUrl,
  compact,
  canWrite,
  busy,
  testId,
  photoTestId,
  onFile,
  onOpen,
  onRemove,
}: {
  placeholder: string;
  imageUrl: string | null;
  compact?: boolean;
  canWrite: boolean;
  busy?: boolean;
  testId?: string;
  photoTestId?: string;
  onFile: (f: File) => void;
  onOpen?: () => void;
  onRemove?: () => void;
}) {
  const inputRef = useRef<HTMLInputElement>(null);
  const [over, setOver] = useState(false);

  const pick = (list: FileList | null) => {
    if (!list || !canWrite) return;
    const img = Array.from(list).find((f) => f.type.startsWith("image/"));
    if (img) onFile(img);
  };

  return (
    <div
      data-testid={testId}
      {...stylex.props(
        styles.slot,
        compact ? styles.slotAngleRadius : styles.slotHeroRadius,
        !!imageUrl && styles.slotFilled,
        over && styles.slotOver,
        hoverReveal.group,
      )}
      onDragOver={canWrite ? (e) => { e.preventDefault(); setOver(true); } : undefined}
      onDragLeave={canWrite ? () => setOver(false) : undefined}
      onDrop={canWrite ? (e) => { e.preventDefault(); setOver(false); pick(e.dataTransfer.files); } : undefined}
    >
      {imageUrl ? (
        <>
          <button type="button" {...stylex.props(styles.slotImgBtn)} aria-label={`View ${placeholder}`} onClick={onOpen}>
            <img {...stylex.props(styles.slotImg)} src={imageUrl} alt={placeholder} loading="lazy" data-testid={photoTestId} />
          </button>
          {canWrite && onRemove && (
            <button
              type="button"
              data-role="remove"
              {...stylex.props(styles.removeBtn)}
              aria-label={`Remove ${placeholder}`}
              onClick={onRemove}
            >
              <Trash size={12} />
            </button>
          )}
        </>
      ) : (
        <button
          type="button"
          {...stylex.props(styles.slotEmptyBtn)}
          disabled={!canWrite || busy}
          aria-label={`Upload ${placeholder}`}
          onClick={() => canWrite && inputRef.current?.click()}
        >
          {!compact && <ImageIcon size={22} />}
          <span {...stylex.props(compact ? styles.slotTitleCompact : styles.slotTitle)}>
            {busy ? "Uploading…" : placeholder}
          </span>
          {canWrite && !busy && (
            <span {...stylex.props(compact ? styles.slotBrowseCompact : styles.slotBrowse)}>
              or <span {...stylex.props(styles.slotBrowseLink)}>browse files</span>
            </span>
          )}
        </button>
      )}
      {canWrite && (
        <input
          ref={inputRef}
          {...stylex.props(styles.hiddenInput)}
          type="file"
          accept="image/*"
          aria-label={`Choose file for ${placeholder}`}
          onChange={(e) => { pick(e.target.files); e.target.value = ""; }}
        />
      )}
    </div>
  );
}

function EditVehicleModal({
  asset,
  token,
  fallbackCategoryId,
  onClose,
}: {
  asset: AssetView;
  token: string | null;
  fallbackCategoryId: string;
  onClose: () => void;
}) {
  const qc = useQueryClient();
  const at = (asset.attributes ?? {}) as Record<string, unknown>;
  const str = (k: string) => (typeof at[k] === "string" ? (at[k] as string) : "");
  const [title, setTitle] = useState(asset.title);
  const [maker, setMaker] = useState(asset.maker ?? "");
  const [colour, setColour] = useState(str("colour"));
  const [registration, setRegistration] = useState(str("registration"));
  const [motDue, setMotDue] = useState(str("mot_due"));
  const [taxDue, setTaxDue] = useState(str("tax_due"));
  const [insuranceDue, setInsuranceDue] = useState(str("insurance_due"));

  const save = useMutation({
    mutationFn: () => {
      const nextAttrs: Record<string, unknown> = { ...at };
      const setOrDrop = (k: string, v: string) => {
        if (v.trim()) nextAttrs[k] = v.trim();
        else delete nextAttrs[k];
      };
      setOrDrop("colour", colour);
      setOrDrop("registration", registration);
      setOrDrop("mot_due", motDue);
      setOrDrop("tax_due", taxDue);
      setOrDrop("insurance_due", insuranceDue);
      return editAsset(asset.id, token, {
        title: title.trim(),
        maker: maker.trim() || null,
        categoryId: asset.categoryId ?? fallbackCategoryId,
        ownershipStatus: asset.ownershipStatus,
        attributes: nextAttrs,
      });
    },
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["assets"] });
      onClose();
    },
  });

  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" aria-label={`Edit ${asset.title}`} onClick={onClose}>
      <form
        {...stylex.props(styles.modal)}
        data-testid="edit-vehicle"
        onClick={(e) => e.stopPropagation()}
        onSubmit={(e) => { e.preventDefault(); if (title.trim()) save.mutate(); }}
      >
        <div {...stylex.props(styles.modalTitle)}>Edit vehicle</div>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.label)}>Title</span>
          <input {...stylex.props(styles.control)} aria-label="Vehicle title" value={title} onChange={(e) => setTitle(e.target.value)} />
        </label>
        <div {...stylex.props(styles.two)}>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Maker</span>
            <input {...stylex.props(styles.control)} aria-label="Maker" value={maker} onChange={(e) => setMaker(e.target.value)} />
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Colour</span>
            <input {...stylex.props(styles.control)} aria-label="Colour" value={colour} onChange={(e) => setColour(e.target.value)} />
          </label>
        </div>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.label)}>Registration</span>
          <input {...stylex.props(styles.control)} aria-label="Registration" value={registration} onChange={(e) => setRegistration(e.target.value)} />
        </label>
        <div {...stylex.props(styles.two)}>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>MOT due</span>
            <input {...stylex.props(styles.control)} type="date" aria-label="MOT due" value={motDue} onChange={(e) => setMotDue(e.target.value)} />
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Road tax due</span>
            <input {...stylex.props(styles.control)} type="date" aria-label="Road tax due" value={taxDue} onChange={(e) => setTaxDue(e.target.value)} />
          </label>
        </div>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.label)}>Insurance renewal</span>
          <input {...stylex.props(styles.control)} type="date" aria-label="Insurance renewal" value={insuranceDue} onChange={(e) => setInsuranceDue(e.target.value)} />
        </label>
        <div {...stylex.props(styles.actions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>Cancel</button>
          <button type="submit" {...stylex.props(styles.primary)} disabled={!title.trim() || save.isPending}>
            {save.isPending ? "Saving…" : "Save changes"}
          </button>
        </div>
      </form>
    </div>
  );
}

export function VehicleShowcaseCard({
  asset,
  garageName,
  fallbackCategoryId,
  onOpen,
}: {
  asset: AssetView;
  garageName: string;
  fallbackCategoryId: string;
  onOpen: () => void;
}) {
  const { token, can } = useAuth();
  const qc = useQueryClient();
  const canWrite = can("asset", "write");
  const [viewer, setViewer] = useState<number | null>(null);
  const [editing, setEditing] = useState(false);

  const docsQ = useQuery({
    queryKey: ["docs-for", "asset", asset.id, token],
    queryFn: () => documentsFor("asset", asset.id, token),
    retry: false,
  });
  const linked = (docsQ.data ?? []).filter((d) => !!d.contentType && d.contentType.startsWith("image/"));
  const byRole = (role: string): LinkedDoc | undefined => linked.find((d) => d.role === role);

  const heroDoc = byRole("hero");
  const heroUrl = heroDoc?.url ?? asset.heroUrl ?? null;

  const invalidate = () => {
    qc.invalidateQueries({ queryKey: ["docs-for", "asset", asset.id] });
    qc.invalidateQueries({ queryKey: ["assets"] });
  };

  const uploadSlot = useMutation({
    mutationFn: async ({ file, role, existingId }: { file: File; role: string; existingId?: string }) => {
      if (existingId) await removePhoto(existingId, "asset", asset.id, token);
      const docId = await uploadAndLink(file, "asset", asset.id, token, {
        category: "photo",
        propertyId: asset.propertyId ?? null,
        role,
      });
      if (role === "hero") await setHeroPhoto(asset.id, token, docId);
      return docId;
    },
    onSuccess: invalidate,
  });

  const removeSlot = useMutation({
    mutationFn: (docId: string) => removePhoto(docId, "asset", asset.id, token),
    onSuccess: invalidate,
  });

  const at = (asset.attributes ?? {}) as Record<string, unknown>;
  const str = (k: string) => (typeof at[k] === "string" && (at[k] as string).trim() ? (at[k] as string).trim() : null);
  const reg = str("registration");
  const colour = str("colour");
  const makerShow = asset.maker && !asset.title.toLowerCase().includes(asset.maker.toLowerCase()) ? asset.maker : null;
  const descriptors = [makerShow, colour].filter(Boolean) as string[];

  const dates = [
    { key: "MOT", ...vehicleKeyDate(at.mot_due) },
    { key: "Road tax", ...vehicleKeyDate(at.tax_due) },
    { key: "Insurance", ...vehicleKeyDate(at.insurance_due) },
  ];

  // Ordered gallery list for Lightbox navigation across hero + angle photos.
  const lightboxPhotos: LinkedDoc[] = [
    ...(heroDoc ? [heroDoc] : heroUrl ? [{ id: "hero", name: `${asset.title} — main photo`, contentType: "image/jpeg", sizeBytes: null, url: heroUrl, expiresInSeconds: 3600 }] : []),
    ...VEHICLE_ANGLES.flatMap((ang) => {
      const d = byRole(ang.role);
      return d && d.id !== heroDoc?.id ? [d] : [];
    }),
  ];
  const openLightboxFor = (url: string | null) => {
    if (!url) return;
    const idx = lightboxPhotos.findIndex((p) => p.url === url);
    if (idx >= 0) setViewer(idx);
  };

  return (
    <div {...stylex.props(styles.card)} data-testid="vehicle-card">
      <div {...stylex.props(styles.grid)}>
        <div {...stylex.props(styles.gallery)}>
          <div {...stylex.props(styles.heroWrap)}>
            <PhotoSlot
              placeholder={`${asset.title} — main photo`}
              imageUrl={heroUrl}
              canWrite={canWrite}
              busy={uploadSlot.isPending && uploadSlot.variables?.role === "hero"}
              testId="vehicle-photo-cell"
              photoTestId="vehicle-photo"
              onFile={(file) => uploadSlot.mutate({ file, role: "hero", existingId: heroDoc?.id })}
              onOpen={() => openLightboxFor(heroUrl)}
              onRemove={heroDoc ? () => removeSlot.mutate(heroDoc.id) : undefined}
            />
          </div>
          <div {...stylex.props(styles.anglesGrid)}>
            {VEHICLE_ANGLES.map((ang) => {
              const doc = byRole(ang.role);
              return (
                <div key={ang.role} {...stylex.props(styles.angleWrap)}>
                  <PhotoSlot
                    placeholder={ang.label}
                    imageUrl={doc?.url ?? null}
                    compact
                    canWrite={canWrite}
                    busy={uploadSlot.isPending && uploadSlot.variables?.role === ang.role}
                    testId={`vehicle-slot-${ang.role}`}
                    onFile={(file) => uploadSlot.mutate({ file, role: ang.role, existingId: doc?.id })}
                    onOpen={() => openLightboxFor(doc?.url ?? null)}
                    onRemove={doc ? () => removeSlot.mutate(doc.id) : undefined}
                  />
                </div>
              );
            })}
          </div>
        </div>

        <div {...stylex.props(styles.details)}>
          <div {...stylex.props(styles.topRow)}>
            <Pill tone="outline"><Pin size={11} />{garageName}</Pill>
            <Pill><Vehicle size={11} />Vehicle</Pill>
            <span {...stylex.props(styles.spacer)} />
            {canWrite && (
              <button
                type="button"
                {...stylex.props(styles.iconBtn)}
                aria-label={`Edit ${asset.title}`}
                title="Edit vehicle"
                onClick={() => setEditing(true)}
              >
                <Edit size={15} />
              </button>
            )}
            <button
              type="button"
              {...stylex.props(styles.iconBtn)}
              aria-label={`Open ${asset.title} in registry`}
              title="Open full registry record"
              onClick={onOpen}
            >
              <External size={15} />
            </button>
          </div>

          <button type="button" {...stylex.props(styles.titleBtn)} onClick={onOpen}>
            {asset.title}
          </button>

          <div {...stylex.props(styles.subRow)}>
            {descriptors.map((part, idx) => (
              <span key={part}>
                {idx > 0 && <span {...stylex.props(styles.dotSep)} />}
                {idx > 0 ? ` ${part}` : part}
              </span>
            ))}
            {descriptors.length > 0 && reg && <span {...stylex.props(styles.dotSep)} />}
            {reg && <span {...stylex.props(styles.regMono)} data-testid="reg-plate">{reg}</span>}
          </div>

          <div {...stylex.props(styles.eyebrow)}>Key dates</div>
          <div {...stylex.props(styles.dateStack)}>
            {dates.map((d) => (
              <div key={d.key} {...stylex.props(styles.dateRow)}>
                <span {...stylex.props(styles.dateKey)}>{d.key}</span>
                <span {...stylex.props(styles.dateVal, d.muted && styles.dateValMuted)}>{d.label}</span>
                {d.tag && (
                  <Pill tone={d.tone}>
                    <span {...stylex.props(styles.pillDot)} />
                    {d.tag}
                  </Pill>
                )}
              </div>
            ))}
          </div>
        </div>
      </div>

      {editing && (
        <EditVehicleModal
          asset={asset}
          token={token}
          fallbackCategoryId={fallbackCategoryId}
          onClose={() => setEditing(false)}
        />
      )}

      <Lightbox
        photos={lightboxPhotos}
        index={viewer}
        onClose={() => setViewer(null)}
        onIndex={setViewer}
      />
    </div>
  );
}
