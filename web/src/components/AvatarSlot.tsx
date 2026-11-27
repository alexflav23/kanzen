import * as stylex from "@stylexjs/stylex";
import { useRef, useState } from "react";
import { useMutation } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Avatar } from "./Avatar";
import { Refresh, Trash, X } from "./icons";
import { uploadDocument } from "../services/documents";
import { removeMyPhoto } from "../services/auth";
import { useAuth } from "../state/AuthContext";
import {
  buildPreviewTransform,
  fileToDataUrl,
  readFileExifTransform,
  renderCroppedAvatar,
  type CropAdjustments,
} from "../features/people/photoCrop";

const styles = stylex.create({
  wrap: { position: "relative", display: "inline-flex", alignItems: "center", flexShrink: 0 },
  btn: {
    appearance: "none",
    padding: 0,
    border: 0,
    borderRadius: "999px",
    backgroundColor: "transparent",
    cursor: "pointer",
    display: "inline-flex",
    transition: "outline-color .15s ease",
    ":hover": { outline: `2px solid ${colors.accent}`, outlineOffset: "1px" },
    ":focus-visible": { outline: `2px solid ${colors.accent}`, outlineOffset: "2px" },
  },
  btnOver: { outline: `2px solid ${colors.accent}`, outlineOffset: "2px" },
  busy: { opacity: 0.65 },
  removeBtn: {
    position: "absolute",
    right: "-4px",
    bottom: "-2px",
    width: "18px",
    height: "18px",
    borderRadius: "999px",
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink2,
    display: "inline-grid",
    placeItems: "center",
    padding: 0,
    cursor: "pointer",
    ":hover": { color: colors.danger, borderColor: colors.danger },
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
  overlay: {
    position: "fixed",
    inset: 0,
    backgroundColor: "rgba(0,0,0,0.5)",
    display: "grid",
    placeItems: "center",
    zIndex: 80,
    padding: "16px",
  },
  modal: {
    width: "380px",
    maxWidth: "100%",
    backgroundColor: colors.bgElev,
    borderRadius: radius.lg,
    border: `1px solid ${colors.line}`,
    padding: "22px",
    boxShadow: colors.shadowPop,
    color: colors.ink,
  },
  modalHead: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    marginBottom: "14px",
  },
  modalTitle: { fontSize: "16px", fontWeight: 600, color: colors.ink },
  closeBtn: {
    width: "28px",
    height: "28px",
    borderRadius: radius.sm,
    border: 0,
    backgroundColor: "transparent",
    color: colors.ink3,
    display: "inline-grid",
    placeItems: "center",
    cursor: "pointer",
  },
  stageWrap: {
    display: "grid",
    placeItems: "center",
    padding: "12px",
    backgroundColor: colors.bgSunken,
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    marginBottom: "14px",
  },
  viewport: {
    width: "184px",
    height: "184px",
    borderRadius: "999px",
    overflow: "hidden",
    border: `2px solid ${colors.accent}`,
    backgroundColor: colors.bg,
    display: "grid",
    placeItems: "center",
    position: "relative",
  },
  previewImg: {
    width: "100%",
    height: "100%",
    objectFit: "cover",
    display: "block",
    transformOrigin: "center center",
    userSelect: "none",
    pointerEvents: "none",
  },
  imgTransform: (transform: string) => ({ transform }),
  rotateRow: {
    display: "flex",
    alignItems: "center",
    justifyContent: "center",
    gap: "8px",
    marginBottom: "12px",
  },
  toolBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "5px",
    padding: "6px 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink2,
    fontSize: "12px",
    fontWeight: 500,
    cursor: "pointer",
  },
  sliderGroup: { display: "flex", flexDirection: "column", gap: "8px", marginBottom: "16px" },
  sliderRow: { display: "grid", gridTemplateColumns: "72px 1fr", alignItems: "center", gap: "10px" },
  sliderLabel: { fontSize: "12px", color: colors.ink3 },
  slider: { width: "100%", cursor: "pointer" },
  actions: { display: "flex", justifyContent: "flex-end", gap: "8px", alignItems: "center" },
  ghost: {
    padding: "7px 13px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink2,
    cursor: "pointer",
    fontSize: "12.5px",
  },
  primary: {
    padding: "7px 14px",
    borderRadius: radius.sm,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    cursor: "pointer",
    fontSize: "12.5px",
    fontWeight: 600,
  },
  err: { fontSize: "12px", color: colors.danger, marginBottom: "10px" },
});

type PendingCrop = {
  file: File;
  dataUrl: string;
  adj: CropAdjustments;
};

/**
 * Interactive round profile avatar slot (Issue #35).
 * Supports selecting/dropping an image, EXIF orientation normalization + interactive square/circle
 * crop & 90° rotation before uploading to the F05 evidence store, replacing, and removing photos.
 */
export function AvatarSlot({
  name,
  photoUrl,
  colour,
  size = 28,
  label,
  testId,
  onUploaded,
  onRemoved,
}: {
  name: string;
  photoUrl?: string | null;
  colour?: string | null;
  size?: number;
  label?: string;
  testId?: string;
  onUploaded?: (documentId: string) => Promise<void> | void;
  onRemoved?: () => Promise<void> | void;
}) {
  const { token, refreshMe } = useAuth();
  const inputRef = useRef<HTMLInputElement>(null);
  const [over, setOver] = useState(false);
  const [pending, setPending] = useState<PendingCrop | null>(null);

  const canRemove = Boolean(photoUrl && (onRemoved || testId === "sidebar-avatar"));

  const upload = useMutation({
    mutationFn: async (cropState: PendingCrop) => {
      const rendered = await renderCroppedAvatar(cropState.file, cropState.dataUrl, cropState.adj);
      const { document } = await uploadDocument(
        {
          name: rendered.fileName,
          category: "photo",
          contentType: rendered.contentType,
          contentBase64: rendered.contentBase64,
        },
        token,
      );
      if (onUploaded) await onUploaded(document.id);
    },
    onSuccess: () => setPending(null),
  });

  const remove = useMutation({
    mutationFn: async () => {
      if (onRemoved) {
        await onRemoved();
      } else if (testId === "sidebar-avatar") {
        await removeMyPhoto(token);
        await refreshMe();
      }
    },
  });

  if (!onUploaded) {
    return (
      <span {...stylex.props(styles.wrap)} data-testid={testId}>
        <Avatar name={name} photoUrl={photoUrl} size={size} colour={colour} />
      </span>
    );
  }

  const openCropFor = async (file: File) => {
    const [dataUrl, exif] = await Promise.all([fileToDataUrl(file), readFileExifTransform(file)]);
    setPending({
      file,
      dataUrl,
      adj: {
        rotationDeg: exif.rotationDeg,
        flipX: exif.flipX,
        zoom: 1,
        offsetX: 0,
        offsetY: 0,
      },
    });
  };

  const pick = (list: FileList | null) => {
    if (!list) return;
    const img = Array.from(list).find((f) => f.type.startsWith("image/") || /\.(jpe?g|png|webp|gif)$/i.test(f.name));
    if (img) void openCropFor(img);
  };

  const rotateBy = (delta: number) => {
    setPending((cur) =>
      cur
        ? {
            ...cur,
            adj: { ...cur.adj, rotationDeg: (((cur.adj.rotationDeg + delta) % 360) + 360) % 360 },
          }
        : null,
    );
  };

  const busy = upload.isPending || remove.isPending;

  return (
    <span
      {...stylex.props(styles.wrap)}
      data-testid={testId}
      onDragOver={(e) => {
        e.preventDefault();
        setOver(true);
      }}
      onDragLeave={() => setOver(false)}
      onDrop={(e) => {
        e.preventDefault();
        setOver(false);
        pick(e.dataTransfer.files);
      }}
    >
      <button
        type="button"
        {...stylex.props(styles.btn, over && styles.btnOver, busy && styles.busy)}
        aria-label={label ?? `Upload photo for ${name}`}
        title={photoUrl ? "Click or drop a photo to replace avatar" : "Click or drop a photo to upload avatar"}
        disabled={busy}
        onClick={() => inputRef.current?.click()}
      >
        <Avatar name={name} photoUrl={photoUrl} size={size} colour={colour} />
      </button>

      {canRemove && (
        <button
          type="button"
          {...stylex.props(styles.removeBtn)}
          aria-label={`Remove photo for ${name}`}
          title="Remove profile photo"
          data-testid="avatar-remove-btn"
          disabled={busy}
          onClick={(e) => {
            e.stopPropagation();
            remove.mutate();
          }}
        >
          <Trash size={10} />
        </button>
      )}

      <input
        ref={inputRef}
        {...stylex.props(styles.hiddenInput)}
        type="file"
        accept="image/*"
        aria-label={`Choose photo for ${name}`}
        onChange={(e) => {
          pick(e.target.files);
          e.target.value = "";
        }}
      />

      {pending && (
        <div
          {...stylex.props(styles.overlay)}
          role="dialog"
          aria-modal="true"
          aria-label={`Crop and orient photo for ${name}`}
          data-testid="avatar-crop-modal"
          onClick={() => !upload.isPending && setPending(null)}
        >
          <div {...stylex.props(styles.modal)} onClick={(e) => e.stopPropagation()}>
            <div {...stylex.props(styles.modalHead)}>
              <div {...stylex.props(styles.modalTitle)}>Crop &amp; orient photo</div>
              <button
                type="button"
                {...stylex.props(styles.closeBtn)}
                aria-label="Close crop dialog"
                disabled={upload.isPending}
                onClick={() => setPending(null)}
              >
                <X size={15} />
              </button>
            </div>

            <div {...stylex.props(styles.stageWrap)}>
              <div {...stylex.props(styles.viewport)}>
                <img
                  {...stylex.props(styles.previewImg, styles.imgTransform(buildPreviewTransform(pending.adj)))}
                  src={pending.dataUrl}
                  alt={`Crop preview for ${name}`}
                  data-testid="avatar-crop-preview"
                />
              </div>
            </div>

            <div {...stylex.props(styles.rotateRow)}>
              <button
                type="button"
                {...stylex.props(styles.toolBtn)}
                aria-label="Rotate left 90 degrees"
                onClick={() => rotateBy(-90)}
              >
                <Refresh size={12} /> Rotate -90°
              </button>
              <button
                type="button"
                {...stylex.props(styles.toolBtn)}
                aria-label="Rotate right 90 degrees"
                onClick={() => rotateBy(90)}
              >
                <Refresh size={12} /> Rotate +90°
              </button>
              <button
                type="button"
                {...stylex.props(styles.toolBtn)}
                aria-label="Reset crop adjustments"
                onClick={() =>
                  setPending((cur) =>
                    cur ? { ...cur, adj: { rotationDeg: 0, flipX: false, zoom: 1, offsetX: 0, offsetY: 0 } } : null,
                  )
                }
              >
                Reset
              </button>
            </div>

            <div {...stylex.props(styles.sliderGroup)}>
              <label {...stylex.props(styles.sliderRow)}>
                <span {...stylex.props(styles.sliderLabel)}>Zoom</span>
                <input
                  {...stylex.props(styles.slider)}
                  type="range"
                  min={1}
                  max={3}
                  step={0.05}
                  aria-label="Zoom"
                  value={pending.adj.zoom}
                  onChange={(e) =>
                    setPending((cur) =>
                      cur ? { ...cur, adj: { ...cur.adj, zoom: Number(e.target.value) } } : null,
                    )
                  }
                />
              </label>
              <label {...stylex.props(styles.sliderRow)}>
                <span {...stylex.props(styles.sliderLabel)}>Horizontal</span>
                <input
                  {...stylex.props(styles.slider)}
                  type="range"
                  min={-100}
                  max={100}
                  step={2}
                  aria-label="Horizontal offset"
                  value={pending.adj.offsetX}
                  onChange={(e) =>
                    setPending((cur) =>
                      cur ? { ...cur, adj: { ...cur.adj, offsetX: Number(e.target.value) } } : null,
                    )
                  }
                />
              </label>
              <label {...stylex.props(styles.sliderRow)}>
                <span {...stylex.props(styles.sliderLabel)}>Vertical</span>
                <input
                  {...stylex.props(styles.slider)}
                  type="range"
                  min={-100}
                  max={100}
                  step={2}
                  aria-label="Vertical offset"
                  value={pending.adj.offsetY}
                  onChange={(e) =>
                    setPending((cur) =>
                      cur ? { ...cur, adj: { ...cur.adj, offsetY: Number(e.target.value) } } : null,
                    )
                  }
                />
              </label>
            </div>

            {upload.isError && <div {...stylex.props(styles.err)}>Failed to upload photo — please try again.</div>}

            <div {...stylex.props(styles.actions)}>
              <button
                type="button"
                {...stylex.props(styles.ghost)}
                disabled={upload.isPending}
                onClick={() => setPending(null)}
              >
                Cancel
              </button>
              <button
                type="button"
                {...stylex.props(styles.primary)}
                data-testid="avatar-crop-save"
                disabled={upload.isPending}
                onClick={() => upload.mutate(pending)}
              >
                {upload.isPending ? "Saving…" : "Save photo"}
              </button>
            </div>
          </div>
        </div>
      )}
    </span>
  );
}
