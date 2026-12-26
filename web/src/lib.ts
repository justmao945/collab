import type { AdminModel, Profile } from "./types";

export interface ProfileFormValues {
  slug: string;
  name: string;
  intendedUse: string;
  prompt: string;
  modelAlias: string;
  effort: string;
  toolPolicy: string;
  defaultProjectId: string;
}

export function effortOptions(model: AdminModel | undefined): string[] {
  const options = model ? [...model.efforts] : [];
  return options.filter((value, index) => options.indexOf(value) === index);
}

export function isActiveStatus(status: string): boolean {
  return status === "queued" || status === "running";
}

export function isTerminalStatus(status: string): boolean {
  return status === "failed" || status === "interrupted" || status === "cancelled" || status === "dead";
}

export function formatTime(iso: string): string {
  if (!iso) return "—";
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return iso;
  return date.toLocaleString();
}

export function validateProfileForm(form: ProfileFormValues, models: AdminModel[]): string | null {
  if (!form.name.trim()) return "Name is required.";
  if (form.name.trim().length > 100) return "Name must be at most 100 characters.";
  if (!form.modelAlias) return "Select a model from the catalog.";
  const model = models.find((m) => m.alias === form.modelAlias);
  if (!model) return "Selected model is not in the catalog.";
  if (form.effort && !model.efforts.includes(form.effort)) {
    return "Selected effort is not supported by this model.";
  }
  if (form.toolPolicy !== "read_only" && form.toolPolicy !== "read_write") {
    return "Tool policy must be read_only or read_write.";
  }
  if (form.toolPolicy === "read_write" && model.maxToolPolicy !== "read_write") {
    return "This model only allows read_only profiles.";
  }
  if (form.slug && !/^[a-z0-9][a-z0-9-]{0,63}$/.test(form.slug.trim())) {
    return "Slug must be lowercase letters, digits, and hyphens (max 64).";
  }
  return null;
}

export function profileToForm(profile: Profile): ProfileFormValues {
  return {
    slug: profile.slug,
    name: profile.name,
    intendedUse: profile.intendedUse,
    prompt: profile.prompt,
    modelAlias: profile.modelAlias,
    effort: profile.effort,
    toolPolicy: profile.toolPolicy,
    defaultProjectId: profile.defaultProjectId,
  };
}

export function effectiveEffortLabel(effort: string): string {
  return effort || "model default";
}

export function toolPolicyAllowsWrite(policy: string): boolean {
  return policy === "read_write";
}
