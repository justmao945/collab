import type {
  AdminModel,
  Device,
  LogEntry,
  Overview,
  PairingList,
  PairingView,
  Profile,
  ProjectDetail,
  SessionInfo,
  Settings,
  Worker,
  WorkerDetail,
} from "./types";

export class ApiError extends Error {
  status: number;
  code: string;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.code = code;
  }
}

interface RequestOptions {
  method?: string;
  body?: unknown;
  headers?: Record<string, string>;
}

async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const headers: Record<string, string> = {
    "X-Collab-Admin": "1",
    ...(options.headers ?? {}),
  };
  let body: string | undefined;
  if (options.body !== undefined) {
    headers["Content-Type"] = "application/json";
    body = typeof options.body === "string" ? options.body : JSON.stringify(options.body);
  }
  const res = await fetch(path, {
    credentials: "same-origin",
    method: options.method ?? "GET",
    headers,
    body,
  });
  const text = await res.text();
  let data: unknown = undefined;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = undefined;
    }
  }
  if (!res.ok) {
    const err = (data as { error?: { code?: string; message?: string } } | undefined)?.error;
    throw new ApiError(res.status, err?.code ?? "http_error", err?.message ?? `request failed (${res.status})`);
  }
  return data as T;
}

export interface ProfilePayload {
  slug: string;
  name: string;
  intendedUse: string;
  prompt: string;
  modelAlias: string;
  effort: string;
  toolPolicy: string;
  defaultProjectId: string;
  revision?: number;
}

export const api = {
  session: () => request<SessionInfo>("/admin/api/session"),
  login: (token: string) =>
    request<{ authenticated: boolean; mode: string }>("/admin/api/session", {
      method: "POST",
      body: { token },
    }),
  logout: () => request<{ authenticated: boolean }>("/admin/api/session/logout", { method: "POST" }),
  overview: () => request<Overview>("/admin/api/overview"),
  projects: () => request<{ projects: ProjectDetail[] }>("/admin/api/projects"),
  models: () => request<{ models: AdminModel[] }>("/admin/api/models"),
  pairing: {
    list: () => request<PairingList>("/admin/api/pairing"),
    create: () => request<PairingView>("/admin/api/pairing", { method: "POST" }),
    revoke: (code: string) =>
      request<{ revoked: boolean }>(`/admin/api/pairing/${encodeURIComponent(code)}/revoke`, { method: "POST" }),
  },
  devices: {
    list: () => request<{ devices: Device[] }>("/admin/api/devices"),
    revoke: (id: string) => request<Device>(`/admin/api/devices/${encodeURIComponent(id)}/revoke`, { method: "POST" }),
    disconnect: (id: string) =>
      request<{ device: Device; disconnected: number }>(`/admin/api/devices/${encodeURIComponent(id)}/disconnect`, {
        method: "POST",
      }),
  },
  workers: {
    list: () => request<{ workers: Worker[] }>("/admin/api/workers"),
    get: (id: string) => request<WorkerDetail>(`/admin/api/workers/${encodeURIComponent(id)}`),
    steer: (id: string, message: string) =>
      request<Worker>(`/admin/api/workers/${encodeURIComponent(id)}/steer`, {
        method: "POST",
        body: { message },
      }),
    abort: (id: string) =>
      request<Worker>(`/admin/api/workers/${encodeURIComponent(id)}/abort`, { method: "POST" }),
  },
  profiles: {
    list: () => request<{ profiles: Profile[] }>("/admin/api/profiles"),
    create: (payload: ProfilePayload) =>
      request<Profile>("/admin/api/profiles", { method: "POST", body: payload }),
    update: (id: string, payload: ProfilePayload & { revision: number }) =>
      request<Profile>(`/admin/api/profiles/${encodeURIComponent(id)}`, { method: "PUT", body: payload }),
    archive: (id: string, revision: number) =>
      request<Profile>(`/admin/api/profiles/${encodeURIComponent(id)}?revision=${revision}`, { method: "DELETE" }),
  },
  settings: () => request<Settings>("/admin/api/settings"),
  logs: (limit = 200) => request<{ logs: LogEntry[] }>(`/admin/api/logs?limit=${limit}`),
};
