import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { api } from "../lib/http/client.js";

const projectRoot = path.resolve(
  path.dirname(fileURLToPath(import.meta.url)),
  "../..",
);
const repositoryRoot = path.resolve(projectRoot, "../..");

const readProjectFile = (relativePath) =>
  readFileSync(path.join(projectRoot, relativePath), "utf8");
const readRepositoryFile = (relativePath) =>
  readFileSync(path.join(repositoryRoot, relativePath), "utf8");

test("Dashboard uses the current protected route and meeting APIs", () => {
  const routes = readProjectFile("src/routes/AppRoutes.jsx");
  const sidebar = readProjectFile("src/components/layout/Sidebar.jsx");
  const dashboard = readProjectFile("src/pages/dashboard/DashboardPage.jsx");

  assert.match(routes, /path="\/" element={<Navigate to="\/dashboard" replace \/>}/);
  assert.match(routes, /path="\/dashboard" element={<DashboardPage \/>}/);
  assert.match(sidebar, /to: "\/dashboard", icon: "dashboard", label: "Tổng quan"/);
  assert.match(dashboard, /getAllMeetings\(\)/);
  assert.match(dashboard, /getMeetings\(/);
  assert.equal([...dashboard.matchAll(/getAllMeetings\(/g)].length, 1);
});

test("product-excluded pages stay unavailable while AI Usage stays visible", () => {
  const routes = readProjectFile("src/routes/AppRoutes.jsx");
  const sidebar = readProjectFile("src/components/layout/Sidebar.jsx");
  const usagePage = readProjectFile("src/pages/governance/ModelGovernancePage.jsx");

  assert.match(routes, /path="\/workspace" element={<Navigate to="\/history" replace \/>}/);
  assert.match(routes, /path="\/admin\/storage" element={<Navigate to="\/history" replace \/>}/);
  assert.match(sidebar, /label: "Mức sử dụng AI"/);
  assert.match(usagePage, /<AIUsageDashboard/);
  assert.doesNotMatch(usagePage, /ModelRegistryPanel|ActiveModelControlCard/);
});

test("Google GIS token, Backend audience, and VPS build use one Client ID setting", () => {
  const loginForm = readProjectFile("src/components/auth/LoginForm.jsx");
  const authProvider = readProjectFile("src/features/auth/AuthProvider.jsx");
  const applicationConfig = readRepositoryFile("src/main/resources/application.yml");
  const compose = readRepositoryFile("deploy/vps/docker-compose.yml");
  const deployEnv = readRepositoryFile("deploy/vps/.env.example");

  assert.match(loginForm, /import\.meta\.env\.VITE_GOOGLE_CLIENT_ID/);
  assert.match(loginForm, /client_id: googleClientId/);
  assert.match(loginForm, /callback: handleGoogleCredential/);
  assert.match(loginForm, /\{googleClientId && \(/);
  assert.match(authProvider, /api\.post\("\/api\/auth\/google", \{ idToken \}, \{ skipAuth: true \}\)/);
  assert.match(authProvider, /completeAuthentication\(response\)/);
  assert.match(authProvider, /tokenStore\.set\(response\.accessToken\)/);
  assert.match(authProvider, /refreshTokenStore\.set\(response\.refreshToken \?\? null\)/);
  assert.match(authProvider, /setStatus\("authenticated"\)/);
  assert.match(applicationConfig, /client-id: \$\{GOOGLE_CLIENT_ID:\}/);
  assert.match(compose, /GOOGLE_CLIENT_ID: \$\{GOOGLE_CLIENT_ID:-\}/);
  assert.match(compose, /VITE_GOOGLE_CLIENT_ID: \$\{GOOGLE_CLIENT_ID:-\}/);
  assert.match(compose, /VITE_API_BASE_URL: https:\/\/\$\{PUBLIC_DOMAIN[^\n]+\/api\/v1/);
  assert.match(deployEnv, /^GOOGLE_CLIENT_ID=$/m);
});

test("Axios resolves Google Login to the complete VPS API endpoint", () => {
  const originalBaseUrl = api.defaults.baseURL;
  api.defaults.baseURL = "https://staging.example.test/api/v1";

  try {
    assert.equal(
      api.getUri({ url: "/api/auth/google" }),
      "https://staging.example.test/api/v1/api/auth/google",
    );
  } finally {
    api.defaults.baseURL = originalBaseUrl;
  }
});
