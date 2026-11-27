import { fileToBase64 } from "../../services/documents";

/**
 * Issue #35 — Pure TypeScript JPEG EXIF orientation parser + square avatar crop/orient canvas pipeline.
 * Gracefully degrades to raw `fileToBase64` in headless/jsdom environments where 2D canvas is unavailable.
 */

export type CropAdjustments = {
  /** Clockwise rotation in degrees (0 | 90 | 180 | 270). */
  rotationDeg: number;
  /** Zoom multiplier >= 1. */
  zoom: number;
  /** Normalized pan offsets in [-100, 100] (percentage of half-excess). */
  offsetX: number;
  offsetY: number;
  /** Horizontal mirror from EXIF orientations 2, 4, 5, 7. */
  flipX?: boolean;
};

/** Parse JPEG EXIF Orientation tag (0x0112), returning 1..8 (defaults to 1 when absent or non-JPEG). */
export function parseExifOrientation(buffer: ArrayBuffer): number {
  const view = new DataView(buffer);
  if (view.byteLength < 4 || view.getUint16(0, false) !== 0xffd8) return 1;

  let offset = 2;
  while (offset + 4 <= view.byteLength) {
    const marker = view.getUint16(offset, false);
    offset += 2;
    if (marker === 0xffda || marker === 0xffd9) break;
    const size = view.getUint16(offset, false);
    if (size < 2 || offset + size > view.byteLength) break;

    if (marker === 0xffe1 && size >= 10) {
      // Check "Exif\0\0"
      if (
        view.getUint32(offset + 2, false) === 0x45786966 &&
        view.getUint16(offset + 6, false) === 0x0000
      ) {
        const tiffStart = offset + 8;
        if (tiffStart + 8 > view.byteLength) return 1;
        const littleEndian = view.getUint16(tiffStart, false) === 0x4949;
        const firstIfdOffset = view.getUint32(tiffStart + 4, littleEndian);
        const ifdStart = tiffStart + firstIfdOffset;
        if (ifdStart + 2 > view.byteLength) return 1;
        const entries = view.getUint16(ifdStart, littleEndian);
        for (let i = 0; i < entries; i++) {
          const entryOffset = ifdStart + 2 + i * 12;
          if (entryOffset + 12 > view.byteLength) break;
          if (view.getUint16(entryOffset, littleEndian) === 0x0112) {
            const val = view.getUint16(entryOffset + 8, littleEndian);
            return val >= 1 && val <= 8 ? val : 1;
          }
        }
      }
    }
    offset += size;
  }
  return 1;
}

/** Convert EXIF orientation (1..8) into initial `{ rotationDeg, flipX }` normalization. */
export function orientationToTransform(exifOrientation: number): { rotationDeg: number; flipX: boolean } {
  switch (exifOrientation) {
    case 2:
      return { rotationDeg: 0, flipX: true };
    case 3:
      return { rotationDeg: 180, flipX: false };
    case 4:
      return { rotationDeg: 180, flipX: true };
    case 5:
      return { rotationDeg: 90, flipX: true };
    case 6:
      return { rotationDeg: 90, flipX: false };
    case 7:
      return { rotationDeg: 270, flipX: true };
    case 8:
      return { rotationDeg: 270, flipX: false };
    default:
      return { rotationDeg: 0, flipX: false };
  }
}

export function fileToDataUrl(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result ?? ""));
    reader.onerror = () => reject(reader.error ?? new Error("Failed to read image"));
    reader.readAsDataURL(file);
  });
}

export async function readFileExifTransform(file: File): Promise<{ rotationDeg: number; flipX: boolean }> {
  try {
    if (typeof file.arrayBuffer === "function") {
      const buf = await file.arrayBuffer();
      return orientationToTransform(parseExifOrientation(buf));
    }
  } catch {
    // Ignore and default to upright
  }
  return { rotationDeg: 0, flipX: false };
}

/** Build a CSS transform string matching the interactive crop preview. */
export function buildPreviewTransform(adj: CropAdjustments): string {
  const tx = Math.max(-100, Math.min(100, adj.offsetX)) * 0.35;
  const ty = Math.max(-100, Math.min(100, adj.offsetY)) * 0.35;
  const scaleX = adj.flipX ? -adj.zoom : adj.zoom;
  return `translate(${tx.toFixed(1)}%, ${ty.toFixed(1)}%) scale(${scaleX.toFixed(3)}, ${adj.zoom.toFixed(3)}) rotate(${adj.rotationDeg}deg)`;
}

/**
 * Render the cropped & oriented square avatar (`outputPx` x `outputPx`) to JPEG/PNG base64.
 * Falls back cleanly to `fileToBase64(file)` when 2D canvas is unavailable (e.g. jsdom unit tests).
 */
export async function renderCroppedAvatar(
  file: File,
  dataUrl: string,
  adj: CropAdjustments,
  outputPx = 512,
): Promise<{ contentBase64: string; contentType: string; fileName: string }> {
  const fallbackName = file.name || "avatar.jpg";
  const fallbackType = file.type && file.type.startsWith("image/") ? file.type : "image/jpeg";

  if (
    typeof document === "undefined" ||
    (typeof navigator !== "undefined" && /jsdom/i.test(navigator.userAgent))
  ) {
    return { contentBase64: await fileToBase64(file), contentType: fallbackType, fileName: fallbackName };
  }

  let ctx: CanvasRenderingContext2D | null = null;
  const canvas = document.createElement("canvas");
  canvas.width = outputPx;
  canvas.height = outputPx;
  try {
    ctx = canvas.getContext("2d");
  } catch {
    ctx = null;
  }

  if (!ctx) {
    return { contentBase64: await fileToBase64(file), contentType: fallbackType, fileName: fallbackName };
  }

  try {
    const img = await new Promise<HTMLImageElement>((resolve, reject) => {
      const el = new Image();
      const timer = setTimeout(() => reject(new Error("Image decode timeout")), 1500);
      el.onload = () => {
        clearTimeout(timer);
        resolve(el);
      };
      el.onerror = () => {
        clearTimeout(timer);
        reject(new Error("Image decode error"));
      };
      el.src = dataUrl;
    });

    const natW = img.naturalWidth || img.width || outputPx;
    const natH = img.naturalHeight || img.height || outputPx;
    const quarterTurns = (((adj.rotationDeg / 90) % 4) + 4) % 4;
    const rotW = quarterTurns % 2 === 1 ? natH : natW;
    const rotH = quarterTurns % 2 === 1 ? natW : natH;

    // Cover-fit square + user zoom
    const coverScale = Math.max(outputPx / rotW, outputPx / rotH) * Math.max(1, adj.zoom);
    const panX = (adj.offsetX / 100) * outputPx * 0.35;
    const panY = (adj.offsetY / 100) * outputPx * 0.35;

    ctx.clearRect(0, 0, outputPx, outputPx);
    ctx.save();
    ctx.translate(outputPx / 2 + panX, outputPx / 2 + panY);
    if (adj.flipX) ctx.scale(-1, 1);
    ctx.rotate((adj.rotationDeg * Math.PI) / 180);
    ctx.drawImage(img, (-natW * coverScale) / 2, (-natH * coverScale) / 2, natW * coverScale, natH * coverScale);
    ctx.restore();

    const outType = fallbackType === "image/png" ? "image/png" : "image/jpeg";
    const exported = canvas.toDataURL(outType, 0.9);
    const b64 = exported.split(",")[1] ?? "";
    if (!b64) {
      return { contentBase64: await fileToBase64(file), contentType: fallbackType, fileName: fallbackName };
    }
    const baseStem = fallbackName.replace(/\.[^.]+$/, "") || "avatar";
    const ext = outType === "image/png" ? "png" : "jpg";
    return { contentBase64: b64, contentType: outType, fileName: `${baseStem}-cropped.${ext}` };
  } catch {
    return { contentBase64: await fileToBase64(file), contentType: fallbackType, fileName: fallbackName };
  }
}
