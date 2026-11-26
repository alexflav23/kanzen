import * as stylex from "@stylexjs/stylex";
import { useRef, useState } from "react";
import { useMutation } from "@tanstack/react-query";
import { colors } from "../styles/tokens.stylex";
import { Avatar } from "./Avatar";
import { fileToBase64, uploadDocument } from "../services/documents";
import { useAuth } from "../state/AuthContext";

const styles = stylex.create({
  wrap: { position: "relative", display: "inline-flex", flexShrink: 0 },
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
});

/**
 * Interactive round profile avatar slot (design: `Kanzen.zip` `#user-avatar-lorna`).
 * Keeps clean initials + F47 colour glow visible until a photo is dropped or selected;
 * uploads the image to the F05 evidence store and invokes `onUploaded(documentId)`.
 */
export function AvatarSlot({
  name,
  photoUrl,
  colour,
  size = 28,
  label,
  testId,
  onUploaded,
}: {
  name: string;
  photoUrl?: string | null;
  colour?: string | null;
  size?: number;
  label?: string;
  testId?: string;
  onUploaded?: (documentId: string) => Promise<void> | void;
}) {
  const { token } = useAuth();
  const inputRef = useRef<HTMLInputElement>(null);
  const [over, setOver] = useState(false);

  const upload = useMutation({
    mutationFn: async (file: File) => {
      const contentBase64 = await fileToBase64(file);
      const { document } = await uploadDocument(
        {
          name: file.name,
          category: "photo",
          contentType: file.type || "image/jpeg",
          contentBase64,
        },
        token,
      );
      if (onUploaded) await onUploaded(document.id);
    },
  });

  if (!onUploaded) {
    return (
      <span {...stylex.props(styles.wrap)} data-testid={testId}>
        <Avatar name={name} photoUrl={photoUrl} size={size} colour={colour} />
      </span>
    );
  }

  const pick = (list: FileList | null) => {
    if (!list) return;
    const img = Array.from(list).find((f) => f.type.startsWith("image/"));
    if (img) upload.mutate(img);
  };

  return (
    <span
      {...stylex.props(styles.wrap)}
      data-testid={testId}
      onDragOver={(e) => { e.preventDefault(); setOver(true); }}
      onDragLeave={() => setOver(false)}
      onDrop={(e) => { e.preventDefault(); setOver(false); pick(e.dataTransfer.files); }}
    >
      <button
        type="button"
        {...stylex.props(styles.btn, over && styles.btnOver, upload.isPending && styles.busy)}
        aria-label={label ?? `Upload photo for ${name}`}
        title="Click or drop a photo to update avatar"
        disabled={upload.isPending}
        onClick={() => inputRef.current?.click()}
      >
        <Avatar name={name} photoUrl={photoUrl} size={size} colour={colour} />
      </button>
      <input
        ref={inputRef}
        {...stylex.props(styles.hiddenInput)}
        type="file"
        accept="image/*"
        aria-label={`Choose photo for ${name}`}
        onChange={(e) => { pick(e.target.files); e.target.value = ""; }}
      />
    </span>
  );
}
