import test from "node:test";
import assert from "node:assert/strict";
import { api } from "../lib/http/client.js";
import {
  createMeetingShareLink,
  getMeetingShareLinks,
  getPublicShareMetadata,
  revokeMeetingShareLink,
  updateMeetingShareLinkPasscode,
  verifyPublicSharePasscode,
} from "../services/shareService.js";

test("share service follows the owner and public-share Backend contracts", async () => {
  const previousAdapter = api.defaults.adapter;
  const previousWindow = globalThis.window;
  globalThis.window = { location: { origin: "https://smartrec.example.test" } };
  const requests = [];
  const meetingId = "a8f17d02-815a-4e41-8c40-75f27a8b9cf1";
  const linkId = "c6f93413-1efb-4d80-afb2-9cba7ae531b1";
  api.defaults.adapter = async (config) => {
    requests.push(config);
    let data = {};
    if (config.url.endsWith("/share-links") && config.method === "get") {
      data = [{ id: linkId, meetingId, status: "ACTIVE", hasPasscode: false }];
    } else if (config.method === "post" && config.url.endsWith("/share-links")) {
      data = {
        shareLink: { id: linkId, meetingId, status: "ACTIVE", hasPasscode: true },
        token: "one-time-token",
        url: "/api/v1/public/share/one-time-token",
      };
    } else if (config.url.endsWith("/public/share/one-time-token/verify")) {
      data = { accessToken: "guest-grant", expiresAt: "2026-12-17T00:15:00Z" };
    } else if (config.url.endsWith("/public/share/one-time-token")) {
      data = { meetingId, title: "Public title", status: "COMPLETED", createdAt: "2026-12-01T00:00:00Z" };
    } else if (config.method === "patch") {
      data = { id: linkId, meetingId, status: "ACTIVE", hasPasscode: true };
    }
    return { data, status: 200, statusText: "OK", headers: {}, config };
  };

  try {
    const listed = await getMeetingShareLinks(meetingId);
    assert.equal(listed.length, 1);
    assert.equal(listed[0].token, null);
    assert.equal(listed[0].shareUrl, null);

    const created = await createMeetingShareLink(meetingId, { expiresInDays: 7, passcode: "safe-pin-4" });
    assert.equal(created.token, "one-time-token");
    assert.ok(created.shareUrl.includes("/shared/meeting/"));
    const createRequest = requests.find((request) => request.method === "post" && request.url.endsWith("/share-links"));
    const body = JSON.parse(createRequest.data);
    assert.ok(body.expiresAt);
    assert.equal(body.passcode, "safe-pin-4");
    assert.equal("scope" in body, false);
    assert.equal("hasPasscode" in body, false);

    await updateMeetingShareLinkPasscode(meetingId, linkId, null);
    await revokeMeetingShareLink(meetingId, linkId);
    const metadata = await getPublicShareMetadata("one-time-token", "guest-grant");
    assert.equal(metadata.title, "Public title");
    const verify = await verifyPublicSharePasscode("one-time-token", "safe-pin-4");
    assert.equal(verify.accessToken, "guest-grant");

    assert.ok(requests.some((request) => request.method === "delete" && request.url.endsWith(`/share-links/${linkId}`)));
    assert.ok(requests.some((request) => request.method === "patch" && JSON.parse(request.data).passcode === null));
    const publicGet = requests.find((request) => request.method === "get" && request.url.endsWith("/public/share/one-time-token"));
    assert.equal(publicGet.skipAuth, true);
    assert.equal(publicGet.headers.Authorization, "Bearer guest-grant");
  } finally {
    api.defaults.adapter = previousAdapter;
    if (previousWindow === undefined) delete globalThis.window;
    else globalThis.window = previousWindow;
  }
});

test("share list errors fail closed instead of returning mocked links", async () => {
  const previousAdapter = api.defaults.adapter;
  api.defaults.adapter = async (config) => {
    const error = new Error("Request failed with status code 403");
    error.response = { status: 403, data: { message: "Meeting access denied" }, config };
    error.config = config;
    throw error;
  };

  try {
    await assert.rejects(getMeetingShareLinks("meeting-id"), /Meeting access denied/);
  } finally {
    api.defaults.adapter = previousAdapter;
  }
});
