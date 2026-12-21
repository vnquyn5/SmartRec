import { validateProductionEnv } from "../src/config/env.js";

const report = validateProductionEnv(process.env);

if (!report.valid) {
  console.error("Production frontend environment validation failed:");
  report.errors.forEach((message) => console.error(`- ${message}`));
  process.exitCode = 1;
} else {
  console.log("Production frontend environment variables passed validation.");
}

report.warnings.forEach((message) => console.warn(`- ${message}`));
