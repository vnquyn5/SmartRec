#!/usr/bin/env node
/**
 * SmartRec Frontend — Production Environment & Handover Readiness Verifier
 * Usage:
 *   npm run verify:prod-env
 *   node scripts/verify-prod-env.mjs .env.production
 */

import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { validateProductionEnv } from "../src/config/env.js";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const PROJECT_ROOT = path.resolve(__dirname, "..");

const REQUIRED_HANDOVER_FILES = [
  ".env.example",
  ".env.production",
  ".env.production.example",
  "nginx.production.conf",
  "Dockerfile.production",
  "HANDOVER_PACKAGE_DRAFT.md",
  "src/config/env.js",
];

function parseDotEnvFile(filePath) {
  const raw = fs.readFileSync(filePath, "utf8");
  const result = {};
  for (const line of raw.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const eqIndex = trimmed.indexOf("=");
    if (eqIndex <= 0) continue;
    const key = trimmed.slice(0, eqIndex).trim();
    const val = trimmed.slice(eqIndex + 1).trim().replace(/^["']|["']$/g, "");
    result[key] = val;
  }
  return result;
}

function main() {
  const missingFiles = REQUIRED_HANDOVER_FILES.filter(
    (rel) => !fs.existsSync(path.join(PROJECT_ROOT, rel)),
  );

  if (missingFiles.length > 0) {
    console.error("[FAIL] Missing required handover/production files:");
    missingFiles.forEach((f) => console.error(`  - ${f}`));
    process.exit(1);
  }

  const targetArg = process.argv[2];
  const envFilePath = targetArg
    ? path.resolve(PROJECT_ROOT, targetArg)
    : fs.existsSync(path.join(PROJECT_ROOT, ".env.production"))
      ? path.join(PROJECT_ROOT, ".env.production")
      : path.join(PROJECT_ROOT, ".env.production.example");

  const envMap = parseDotEnvFile(envFilePath);
  const report = validateProductionEnv(envMap);

  console.log(`Checked Production Env File: ${path.relative(PROJECT_ROOT, envFilePath)}`);
  console.log(`Checked Handover Package Files: ${REQUIRED_HANDOVER_FILES.length}/${REQUIRED_HANDOVER_FILES.length} present`);

  if (report.warnings.length > 0) {
    console.log("Warnings:");
    report.warnings.forEach((w) => console.log(`  [WARN] ${w}`));
  }

  if (!report.valid) {
    console.error("Errors:");
    report.errors.forEach((e) => console.error(`  [ERROR] ${e}`));
    process.exit(1);
  }

  console.log("[PASS] Production environment configuration and handover files are valid.");
}

main();

