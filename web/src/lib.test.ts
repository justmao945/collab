// @ts-expect-error Node fs is available in the Vitest runtime; browser app code never imports it.
import { readFileSync } from "node:fs";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { ActionCell, PairingPage } from "./App";
import {
  ALLOWED_EFFORTS,
  buildModelPayload,
  buildProfilePayload,
  buildProjectPayload,
  buildSettingsPayload,
  effectiveEffortLabel,
  effortOptions,
  isActiveStatus,
  isTerminalStatus,
  parseEfforts,
  profileToForm,
  projectToForm,
  settingsToForm,
  validateModelForm,
  validateProfileForm,
  validateProjectForm,
  validateSettingsForm,
  type ModelFormValues,
  type ProfileFormValues,
  type ProjectFormValues,
  type SettingsFormValues,
} from "./lib";
import type { AdminModel, PairingList, Profile, ProjectDetail, Settings } from "./types";

const css = readFileSync(new URL("./styles.css", import.meta.url), "utf8");

const model: AdminModel = {
  alias: "m1",
  name: "Model One",
  provider: "acme",
  modelId: "m1-pro",
  efforts: ["low", "high", "max"],
  defaultEffort: "low",
  revision: 2,
};

const baseForm: ProfileFormValues = {
  slug: "reviewer",
  name: "Reviewer",
  intendedUse: "Review changes",
  modelAlias: "m1",
  effort: "low",
};

const project: ProjectDetail = {
  id: "proj",
  name: "Project",
  root: "/tmp/project",
  maxWorkers: 2,
  activeWorkers: 0,
  revision: 3,
};

const settings: Settings = {
  serverName: "Test Server",
  version: "0.1.0",
  listen: "0.0.0.0:7443",
  adminListen: "127.0.0.1:8080",
  publicOrigin: "http://192.168.1.20:7443",
  dataDir: "/tmp/collab",
  ompPath: "omp",
  startedAt: "2026-01-01T00:00:00Z",
  epoch: "epoch",
  headSeq: 1,
  revision: 4,
  projects: [project],
  models: [model],
  limits: { maxActiveWorkers: 16, pairingCodeTTLSeconds: 300 },
};

describe("lib helpers", () => {
  it("deduplicates effort options", () => {
    expect(effortOptions(model)).toEqual(["low", "high", "max"]);
    expect(effortOptions({ ...model, efforts: ["low", "high", "low"] })).toEqual(["low", "high"]);
    expect(effortOptions(undefined)).toEqual([]);
  });

  it("classifies worker statuses", () => {
    expect(isActiveStatus("queued")).toBe(true);
    expect(isActiveStatus("running")).toBe(true);
    expect(isActiveStatus("idle")).toBe(false);
    expect(isTerminalStatus("failed")).toBe(true);
    expect(isTerminalStatus("cancelled")).toBe(true);
    expect(isTerminalStatus("idle")).toBe(false);
  });

  it("validates profile form fields without tool-policy or prompt rules", () => {
    expect(validateProfileForm(baseForm, [model])).toBeNull();
    expect(validateProfileForm({ ...baseForm, name: " " }, [model])).toContain("Name");
    expect(validateProfileForm({ ...baseForm, modelAlias: "missing" }, [model])).toContain("catalog");
    expect(validateProfileForm({ ...baseForm, effort: "turbo" }, [model])).toContain("effort");
    expect(validateProfileForm({ ...baseForm, slug: "Bad Slug" }, [model])).toContain("Slug");
  });

  it("round-trips profile form and labels model default effort", () => {
    const profile: Profile = {
      id: "p1",
      slug: "reviewer",
      name: "Reviewer",
      intendedUse: "Review changes",
      prompt: "Read-only stored prompt",
      modelAlias: "m1",
      effort: "",
      revision: 2,
      archived: false,
    };
    const form = profileToForm(profile);
    expect(form).toEqual({ ...baseForm, effort: "" });
    expect("prompt" in form).toBe(false);
    expect(effectiveEffortLabel("")).toBe("model default");
    expect(effectiveEffortLabel("high")).toBe("high");
  });

  it("builds Admin profile payloads without a prompt field", () => {
    const payload = buildProfilePayload({ ...baseForm, name: "  Reviewer  ", intendedUse: "  Reviews  " });
    expect(payload).toEqual({
      slug: "reviewer",
      name: "Reviewer",
      intendedUse: "Reviews",
      modelAlias: "m1",
      effort: "low",
    });
    expect("prompt" in payload).toBe(false);
    expect(JSON.stringify(payload)).not.toContain("prompt");
  });

  it("validates and builds project forms", () => {
    const form: ProjectFormValues = projectToForm(project);
    expect(validateProjectForm(form, true)).toBeNull();
    expect(validateProjectForm({ id: "new-proj", name: "New", root: "/tmp/new", maxWorkers: "1" }, false)).toBeNull();
    expect(buildProjectPayload(form)).toEqual({ name: "Project", root: "/tmp/project", maxWorkers: 2 });
    expect(validateProjectForm({ ...form, id: "bad id" }, false)).toContain("ID");
    expect(validateProjectForm({ ...form, root: "relative/path" }, true)).toContain("absolute");
    expect(validateProjectForm({ ...form, maxWorkers: "0" }, true)).toContain("Max workers");
  });

  it("parses efforts and validates/builds model forms", () => {
    const form: ModelFormValues = {
      alias: "custom",
      name: "Custom Model",
      provider: "acme",
      modelId: "custom-1",
      efforts: "low, high, max",
      defaultEffort: "high",
    };
    expect(parseEfforts(form.efforts)).toEqual(["low", "high", "max"]);
    expect(validateModelForm(form, false)).toBeNull();
    expect(buildModelPayload(form)).toEqual({
      name: "Custom Model",
      provider: "acme",
      modelId: "custom-1",
      efforts: ["low", "high", "max"],
      defaultEffort: "high",
    });
    expect(validateModelForm({ ...form, alias: "bad alias" }, false)).toContain("alias");
    expect(validateModelForm({ ...form, efforts: "low, turbo" }, false)).toContain("Unsupported effort");
    expect(validateModelForm({ ...form, efforts: "low, low" }, false)).toContain("Duplicate effort");
    expect(validateModelForm({ ...form, defaultEffort: "max" }, false)).toBeNull();
    expect(validateModelForm({ ...form, defaultEffort: "off" }, false)).toContain("Default effort");
    expect(ALLOWED_EFFORTS).toContain("off");
    expect(ALLOWED_EFFORTS).toContain("max");
  });

  it("validates settings forms and builds numeric limits", () => {
    const form: SettingsFormValues = settingsToForm(settings);
    expect(form.revision).toBe(4);
    expect(form.limits.maxActiveWorkers).toBe("16");
    expect(validateSettingsForm(form)).toBeNull();
    expect(buildSettingsPayload(form)).toEqual({
      serverName: "Test Server",
      publicOrigin: "http://192.168.1.20:7443",
      ompPath: "omp",
      limits: { maxActiveWorkers: 16, pairingCodeTTLSeconds: 300 },
      revision: 4,
    });
    expect(validateSettingsForm({ ...form, serverName: " " })).toContain("Server name");
    expect(validateSettingsForm({ ...form, publicOrigin: "https://192.168.1.20:7443" })).toContain("http://");
    expect(validateSettingsForm({ ...form, limits: { ...form.limits, maxProfiles: "0" } })).toContain("maxProfiles");
  });
});

describe("Admin layout regressions", () => {
  it("renders table actions inside a non-flex table cell wrapper", () => {
    const markup = renderToStaticMarkup(
      createElement(ActionCell, null, createElement("button", { className: "btn subtle" }, "Edit")),
    );
    expect(markup).toContain('<td class="action-cell"><div class="action-row"><button');
    expect(markup).not.toContain('class="actions"');
  });

  it("keeps action-row CSS off table cells so row borders stay aligned", () => {
    expect(css).not.toMatch(/(^|\n)\s*\.actions\s*\{/);
    expect(css).not.toMatch(/td[^{]*\{[^}]*display:\s*flex/);
    expect(css).toMatch(/\.action-cell\s*\{[^}]*vertical-align:\s*middle/);
    const actionRow = css.match(/\.action-row\s*\{[^}]*\}/)?.[0] ?? "";
    expect(actionRow).toMatch(/display:\s*flex/);
    expect(actionRow).toMatch(/flex-wrap:\s*wrap/);
    expect(actionRow).toMatch(/align-items:\s*center/);
  });

  it("renders pairing QR cards without SPKI/HTTPS and with fixed image dimensions", () => {
    const pairing: PairingList = {
      serverName: "Test Server",
      origin: "http://192.168.1.20:7443",
      codes: [
        {
          code: "short-code",
          expiresAt: "2026-01-01T00:05:00Z",
          payload: { v: 1, origin: "http://192.168.1.20:7443", code: "short-code", name: "Test Server" },
          qrPayload: '{"v":1,"origin":"http://192.168.1.20:7443","code":"short-code","name":"Test Server"}',
          qrPngDataUrl: "data:image/png;base64,AAAA",
        },
      ],
    };
    const markup = renderToStaticMarkup(
      createElement(PairingPage, {
        pairing,
        devices: [],
        busy: false,
        createCode: async () => {},
        revokeCode: async () => {},
        revokeDevice: async () => {},
        disconnectDevice: async () => {},
      }),
    );
    expect(markup).toContain('class="pair-card"');
    expect(markup).toContain('class="pair-info"');
    expect(markup).toContain('class="mono pair-code"');
    expect(markup).toContain('width="220" height="220"');
    expect(markup).toContain("http://192.168.1.20:7443");
    expect(markup).not.toContain("spki");
    expect(markup).not.toContain("SPKI");
    expect(markup).not.toContain("https://");
    expect(markup).not.toContain("TLS");
    expect(markup).not.toContain('class="actions"');
  });

  it("uses a responsive grid pair card with wrapping content and no QR overflow", () => {
    const pairCard = css.match(/\.pair-card\s*\{[^}]*\}/)?.[0] ?? "";
    expect(pairCard).toMatch(/display:\s*grid/);
    expect(pairCard).toMatch(/grid-template-columns:\s*220px\s+minmax\(0,\s*1fr\)/);
    expect(pairCard).toMatch(/min-width:\s*0/);
    expect(pairCard).not.toMatch(/display:\s*flex/);

    const pairImg = css.match(/\.pair-card\s+img\s*\{[^}]*\}/)?.[0] ?? "";
    expect(pairImg).toMatch(/width:\s*220px/);
    expect(pairImg).toMatch(/max-width:\s*100%/);
    expect(pairImg).toMatch(/height:\s*auto/);
    expect(pairImg).toMatch(/aspect-ratio:\s*1\s*\/\s*1/);

    const pairInfo = css.match(/\.pair-info\s*\{[^}]*\}/)?.[0] ?? "";
    expect(pairInfo).toMatch(/min-width:\s*0/);
    expect(css).toMatch(/\.pair-info\s*>\s*\*\s*\{[^}]*min-width:\s*0[^}]*overflow-wrap:\s*anywhere/);
    expect(css).toMatch(/\.pairing-meta\s+span\s*\{[^}]*overflow-wrap:\s*anywhere/);
    expect(css).toMatch(/\.pair-actions\s*\{[^}]*display:\s*flex[^}]*flex-wrap:\s*wrap/);

    const narrow = css.match(/@media\s*\(max-width:\s*620px\)\s*\{[\s\S]*?\n\}/)?.[0] ?? "";
    expect(narrow).toMatch(/\.pairing-grid\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\)/);
    expect(narrow).toMatch(/\.pair-card\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\)/);
  });
});
