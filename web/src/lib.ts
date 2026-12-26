import type { ModelPayload, ProfilePayload, ProjectPayload, SettingsPayload } from "./api";
import type { AdminModel, Profile, ProjectDetail, Settings } from "./types";

export const ALLOWED_EFFORTS = ["off", "minimal", "low", "medium", "high", "xhigh", "max", "persistent", "auto"];

export interface ProfileFormValues {
  slug: string;
  name: string;
  intendedUse: string;
  modelAlias: string;
  effort: string;
}

export interface ProjectFormValues {
  id: string;
  name: string;
  root: string;
  maxWorkers: string;
}

export interface ModelFormValues {
  alias: string;
  name: string;
  provider: string;
  modelId: string;
  efforts: string;
  defaultEffort: string;
}

export interface SettingsFormValues {
  serverName: string;
  publicOrigin: string;
  ompPath: string;
  limits: Record<string, string>;
  revision: number;
}

export function effortOptions(model: AdminModel | undefined): string[] {
  const options = model ? [...model.efforts] : [];
  return options.filter((value, index) => options.indexOf(value) === index);
}

export function parseEfforts(input: string): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const raw of input.split(",")) {
    const effort = raw.trim();
    if (effort && !seen.has(effort)) {
      seen.add(effort);
      out.push(effort);
    }
  }
  return out;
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
  if (form.intendedUse.trim().length > 500) return "Intended use must be at most 500 characters.";
  if (!form.modelAlias) return "Select a model from the catalog.";
  const model = models.find((m) => m.alias === form.modelAlias);
  if (!model) return "Selected model is not in the catalog.";
  if (form.effort && !model.efforts.includes(form.effort)) {
    return "Selected effort is not supported by this model.";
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
    modelAlias: profile.modelAlias,
    effort: profile.effort,
  };
}

// Admin profile edits intentionally omit `prompt`: server updates preserve the
// stored prompt when the field is absent, and the Admin UI never changes it.
export function buildProfilePayload(form: ProfileFormValues): ProfilePayload {
  return {
    slug: form.slug.trim(),
    name: form.name.trim(),
    intendedUse: form.intendedUse.trim(),
    modelAlias: form.modelAlias,
    effort: form.effort,
  };
}

export function projectToForm(project: ProjectDetail): ProjectFormValues {
  return {
    id: project.id,
    name: project.name,
    root: project.root,
    maxWorkers: String(project.maxWorkers),
  };
}

export function validateProjectForm(form: ProjectFormValues, editing: boolean): string | null {
  if (!editing) {
    const id = form.id.trim();
    if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(id)) {
      return "Project ID must start with a letter or digit and use only letters, digits, dots, underscores, or hyphens (max 64).";
    }
  }
  if (!form.name.trim()) return "Name is required.";
  if (form.name.trim().length > 100) return "Name must be at most 100 characters.";
  if (!form.root.trim().startsWith("/")) return "Root must be an absolute path.";
  const maxWorkers = Number(form.maxWorkers);
  if (!Number.isInteger(maxWorkers) || maxWorkers < 1) return "Max workers must be a positive integer.";
  return null;
}

export function buildProjectPayload(form: ProjectFormValues): ProjectPayload {
  return {
    name: form.name.trim(),
    root: form.root.trim(),
    maxWorkers: Number(form.maxWorkers),
  };
}

export function validateModelForm(form: ModelFormValues, editing: boolean): string | null {
  if (!editing && !/^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(form.alias.trim())) {
    return "Model alias must start with a letter or digit and use only letters, digits, dots, underscores, or hyphens (max 64).";
  }
  if (!form.name.trim()) return "Name is required.";
  if (form.name.trim().length > 100) return "Name must be at most 100 characters.";
  if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(form.provider.trim())) {
    return "Provider must start with a letter or digit and use only letters, digits, dots, underscores, or hyphens (max 64).";
  }
  const modelId = form.modelId.trim();
  if (!modelId || modelId.startsWith("-") || /[\s\x00-\x1f\x7f]/.test(modelId)) {
    return "Model ID must be non-empty and contain no whitespace or leading hyphen.";
  }
  const efforts = parseEfforts(form.efforts);
  const seen = new Set<string>();
  for (const raw of form.efforts.split(",")) {
    const effort = raw.trim();
    if (!effort) continue;
    if (!ALLOWED_EFFORTS.includes(effort)) {
      return `Unsupported effort "${effort}". Allowed: ${ALLOWED_EFFORTS.join(", ")}.`;
    }
    if (seen.has(effort)) return `Duplicate effort "${effort}".`;
    seen.add(effort);
  }
  if (form.defaultEffort && !efforts.includes(form.defaultEffort)) {
    return "Default effort must be one of the listed efforts.";
  }
  return null;
}

export function buildModelPayload(form: ModelFormValues): ModelPayload {
  return {
    name: form.name.trim(),
    provider: form.provider.trim(),
    modelId: form.modelId.trim(),
    efforts: parseEfforts(form.efforts),
    defaultEffort: form.defaultEffort,
  };
}

export function settingsToForm(settings: Settings): SettingsFormValues {
  const limits: Record<string, string> = {};
  for (const [key, value] of Object.entries(settings.limits)) {
    limits[key] = String(value);
  }
  return {
    serverName: settings.serverName,
    publicOrigin: settings.publicOrigin,
    ompPath: settings.ompPath,
    limits,
    revision: settings.revision,
  };
}

export function validateSettingsForm(form: SettingsFormValues): string | null {
  const name = form.serverName.trim();
  if (!name) return "Server name is required.";
  if (name.length > 100) return "Server name must be at most 100 characters.";
  if (!form.publicOrigin.trim().startsWith("http://")) return "Public origin must be a plaintext http:// LAN origin.";
  if (!form.ompPath.trim()) return "omp binary path is required.";
  for (const [key, raw] of Object.entries(form.limits)) {
    const value = Number(raw);
    if (!Number.isInteger(value) || value < 1) {
      return `Limit ${key} must be a positive integer.`;
    }
  }
  return null;
}

export function buildSettingsPayload(form: SettingsFormValues): SettingsPayload {
  const limits: Record<string, number> = {};
  for (const [key, raw] of Object.entries(form.limits)) {
    limits[key] = Number(raw);
  }
  return {
    serverName: form.serverName.trim(),
    publicOrigin: form.publicOrigin.trim(),
    ompPath: form.ompPath.trim(),
    limits,
    revision: form.revision,
  };
}

export function effectiveEffortLabel(effort: string): string {
  return effort || "model default";
}
