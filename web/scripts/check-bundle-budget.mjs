#!/usr/bin/env node
/**
 * #25 — Production bundle size budget monitor & regression gate.
 * Measures raw + gzip sizes across `dist/assets/*.{js,css}`, writes `dist/bundle-report.json`,
 * and fails non-zero if initial entry, StyleX CSS, vendor chunks, or lazy route chunks exceed budget.
 */
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";

const distDir = path.resolve(process.cwd(), "dist");
const assetsDir = path.join(distDir, "assets");

if (!fs.existsSync(assetsDir)) {
  console.error(`Bundle budget check failed: ${assetsDir} not found. Run 'npm run build' first.`);
  process.exit(1);
}

const BUDGETS_KB = {
  entryJsGzipMax: 110,      // App shell + Auth + BootSplash entry JS (gzip)
  entryCssGzipMax: 35,      // Extracted atomic StyleX CSS (gzip)
  vendorChunkGzipMax: 160,  // Any single split vendor chunk (react, lexical, cognito)
  routeChunkGzipMax: 75,    // Any lazy-loaded page chunk (gzip)
  initialTotalGzipMax: 260, // Entry JS + vendor-react + vendor-cognito + CSS combined (gzip)
};

const indexHtml = fs.readFileSync(path.join(distDir, "index.html"), "utf8");
const initialAssetRefs = new Set(
  Array.from(indexHtml.matchAll(/(?:src|href)="\/assets\/([^"]+)"/g), (m) => m[1]),
);

const files = fs
  .readdirSync(assetsDir)
  .filter((f) => f.endsWith(".js") || f.endsWith(".css"))
  .sort();

const entries = files.map((file) => {
  const buf = fs.readFileSync(path.join(assetsDir, file));
  const gz = zlib.gzipSync(buf, { level: 9 });
  const rawKb = Number((buf.length / 1024).toFixed(2));
  const gzipKb = Number((gz.length / 1024).toFixed(2));
  const isCss = file.endsWith(".css");
  const isInitial = initialAssetRefs.has(file);
  const isVendor = file.startsWith("vendor-");
  const category = isCss
    ? "css"
    : isVendor
      ? "vendor"
      : isInitial || file.startsWith("index-")
        ? "entry"
        : "route";
  return { file, category, isInitial, rawKb, gzipKb };
});

const failures = [];
let initialTotalGzipKb = 0;

for (const e of entries) {
  if (e.isInitial) initialTotalGzipKb += e.gzipKb;
  if (e.category === "entry" && e.gzipKb > BUDGETS_KB.entryJsGzipMax) {
    failures.push(`Entry JS ${e.file} is ${e.gzipKb} KB gzip (budget <= ${BUDGETS_KB.entryJsGzipMax} KB)`);
  } else if (e.category === "css" && e.gzipKb > BUDGETS_KB.entryCssGzipMax) {
    failures.push(`StyleX CSS ${e.file} is ${e.gzipKb} KB gzip (budget <= ${BUDGETS_KB.entryCssGzipMax} KB)`);
  } else if (e.category === "vendor" && e.gzipKb > BUDGETS_KB.vendorChunkGzipMax) {
    failures.push(`Vendor chunk ${e.file} is ${e.gzipKb} KB gzip (budget <= ${BUDGETS_KB.vendorChunkGzipMax} KB)`);
  } else if (e.category === "route" && e.gzipKb > BUDGETS_KB.routeChunkGzipMax) {
    failures.push(`Route chunk ${e.file} is ${e.gzipKb} KB gzip (budget <= ${BUDGETS_KB.routeChunkGzipMax} KB)`);
  }
}

initialTotalGzipKb = Number(initialTotalGzipKb.toFixed(2));
if (initialTotalGzipKb > BUDGETS_KB.initialTotalGzipMax) {
  failures.push(
    `Initial-load total (${initialTotalGzipKb} KB gzip) exceeds budget <= ${BUDGETS_KB.initialTotalGzipMax} KB`,
  );
}

const report = {
  generatedAt: new Date().toISOString(),
  budgetsKb: BUDGETS_KB,
  initialTotalGzipKb,
  passed: failures.length === 0,
  failures,
  assets: entries,
};

fs.writeFileSync(path.join(distDir, "bundle-report.json"), JSON.stringify(report, null, 2));

console.log(`\nKanzen Web Bundle Report — initial payload: ${initialTotalGzipKb} KB gzip (budget <= ${BUDGETS_KB.initialTotalGzipMax} KB)`);
for (const e of entries.filter((a) => a.isInitial || a.gzipKb >= 10)) {
  console.log(`  [${e.category.padEnd(6)}] ${e.file.padEnd(36)} ${String(e.rawKb).padStart(7)} KB raw | ${String(e.gzipKb).padStart(6)} KB gzip`);
}

if (failures.length > 0) {
  console.error("\nBundle budget regression(s) detected:");
  for (const f of failures) console.error(`  - ${f}`);
  process.exit(1);
}
console.log("Bundle budgets passed.\n");
