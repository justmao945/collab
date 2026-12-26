import { describe, expect, it } from "vitest";
import { effortOptions, effectiveEffortLabel, isActiveStatus, isTerminalStatus, profileToForm, validateProfileForm } from "./lib";
import type { AdminModel, Profile } from "./types";

const model: AdminModel = {
  alias: "m1",
  name: "Model One",
  provider: "acme",
  modelId: "m1-pro",
  efforts: ["low", "high", "low"],
  defaultEffort: "low",
  maxToolPolicy: "read_only",
};

const baseForm = {
  slug: "reviewer",
  name: "Reviewer",
  intendedUse: "Review changes",
  prompt: "Be careful",
  modelAlias: "m1",
  effort: "low",
  toolPolicy: "read_only",
  defaultProjectId: "",
};

describe("lib helpers", () => {
  it("deduplicates effort options", () => {
    expect(effortOptions(model)).toEqual(["low", "high"]);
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

  it("validates profile form against catalog policy and effort", () => {
    expect(validateProfileForm(baseForm, [model])).toBeNull();
    expect(validateProfileForm({ ...baseForm, name: " " }, [model])).toContain("Name");
    expect(validateProfileForm({ ...baseForm, modelAlias: "missing" }, [model])).toContain("catalog");
    expect(validateProfileForm({ ...baseForm, effort: "max" }, [model])).toContain("effort");
    expect(validateProfileForm({ ...baseForm, toolPolicy: "read_write" }, [model])).toContain("read_only");
    expect(validateProfileForm({ ...baseForm, slug: "Bad Slug" }, [model])).toContain("Slug");
  });

  it("round-trips profile form and labels model default effort", () => {
    const profile: Profile = {
      id: "p1",
      slug: "reviewer",
      name: "Reviewer",
      intendedUse: "Review changes",
      prompt: "Be careful",
      modelAlias: "m1",
      effort: "",
      toolPolicy: "read_only",
      defaultProjectId: "",
      revision: 2,
      archived: false,
    };
    expect(profileToForm(profile)).toEqual({ ...baseForm, effort: "" });
    expect(effectiveEffortLabel("")).toBe("model default");
    expect(effectiveEffortLabel("high")).toBe("high");
  });
});
