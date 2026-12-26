import { useCallback, useEffect, useState } from "react";
import type { ReactNode } from "react";
import { api, ApiError, type ProfilePayload, type SettingsPayload } from "./api";
import {
  buildModelPayload,
  buildProfilePayload,
  buildProjectPayload,
  buildSettingsPayload,
  effectiveEffortLabel,
  effortOptions,
  formatTime,
  isActiveStatus,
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
import type {
  AdminModel,
  Device,
  LogEntry,
  Overview,
  PairingList,
  Profile,
  ProjectDetail,
  Settings,
  Worker,
  WorkerDetail,
} from "./types";

type Page = "overview" | "projects" | "pairing" | "workers" | "profiles" | "settings";

const NAV: { id: Page; label: string }[] = [
  { id: "overview", label: "Overview" },
  { id: "projects", label: "Projects & Models" },
  { id: "pairing", label: "Pairing & Devices" },
  { id: "workers", label: "Workers & Tasks" },
  { id: "profiles", label: "Profiles" },
  { id: "settings", label: "Settings & Logs" },
];

function errorMessage(err: unknown): string {
  if (err instanceof ApiError) return `${err.message} (${err.code})`;
  if (err instanceof Error) return err.message;
  return "Unexpected error";
}

export function ActionCell({ children }: { children?: ReactNode }) {
  return (
    <td className="action-cell">
      <div className="action-row">{children}</div>
    </td>
  );
}

type ProfileFormState = ProfileFormValues & { id?: string; revision?: number; prompt?: string };
type ProjectFormState = ProjectFormValues & { revision?: number };
type ModelFormState = ModelFormValues & { revision?: number };

export default function App() {
  const [page, setPage] = useState<Page>("overview");
  const [banner, setBanner] = useState("");
  const [overview, setOverview] = useState<Overview | null>(null);
  const [projects, setProjects] = useState<ProjectDetail[]>([]);
  const [models, setModels] = useState<AdminModel[]>([]);
  const [profiles, setProfiles] = useState<Profile[]>([]);
  const [devices, setDevices] = useState<Device[]>([]);
  const [workers, setWorkers] = useState<Worker[]>([]);
  const [pairing, setPairing] = useState<PairingList | null>(null);
  const [settings, setSettings] = useState<Settings | null>(null);
  const [logs, setLogs] = useState<LogEntry[]>([]);
  const [selectedWorkerId, setSelectedWorkerId] = useState<string>("");
  const [workerDetail, setWorkerDetail] = useState<WorkerDetail | null>(null);
  const [busy, setBusy] = useState(false);
  const [profileForm, setProfileForm] = useState<ProfileFormState | null>(null);

  const handleErr = useCallback((err: unknown) => {
    setBanner(errorMessage(err));
  }, []);

  const loadAll = useCallback(async () => {
    try {
      const [ov, prj, mods, profs, devs, wrk, st, lg] = await Promise.all([
        api.overview(),
        api.projects.list(),
        api.models.list(),
        api.profiles.list(),
        api.devices.list(),
        api.workers.list(),
        api.settings(),
        api.logs(200),
      ]);
      setOverview(ov);
      setProjects(prj.projects);
      setModels(mods.models);
      setProfiles(profs.profiles);
      setDevices(devs.devices);
      setWorkers(wrk.workers);
      setSettings(st);
      setLogs(lg.logs);
    } catch (err) {
      handleErr(err);
    }
  }, [handleErr]);

  const loadPairing = useCallback(async () => {
    try {
      setPairing(await api.pairing.list());
    } catch (err) {
      handleErr(err);
    }
  }, [handleErr]);

  useEffect(() => {
    let alive = true;
    const tick = async () => {
      if (!alive) return;
      await loadAll();
      if (page === "pairing") await loadPairing();
    };
    void tick();
    const id = window.setInterval(() => void tick(), 2500);
    return () => {
      alive = false;
      window.clearInterval(id);
    };
  }, [page, loadAll, loadPairing]);

  useEffect(() => {
    if (!selectedWorkerId) {
      setWorkerDetail(null);
      return;
    }
    let alive = true;
    const load = async () => {
      try {
        const detail = await api.workers.get(selectedWorkerId);
        if (alive) setWorkerDetail(detail);
      } catch (err) {
        if (alive) handleErr(err);
      }
    };
    void load();
    const id = window.setInterval(() => void load(), 2000);
    return () => {
      alive = false;
      window.clearInterval(id);
    };
  }, [selectedWorkerId, handleErr]);

  const run = async (fn: () => Promise<void>): Promise<boolean> => {
    setBusy(true);
    setBanner("");
    try {
      await fn();
      await loadAll();
      if (page === "pairing") await loadPairing();
      if (selectedWorkerId) setWorkerDetail(await api.workers.get(selectedWorkerId));
      return true;
    } catch (err) {
      handleErr(err);
      return false;
    } finally {
      setBusy(false);
    }
  };

  const serverName = settings?.serverName ?? overview?.serverName ?? "collab";
  const version = settings?.version ?? overview?.version ?? "";

  return (
    <div className="app-shell">
      <aside className="sidebar">
        <div className="brand">
          <div className="brand-mark">collab</div>
          <div className="brand-sub">{serverName}</div>
        </div>
        <nav className="nav">
          {NAV.map((item) => (
            <button
              key={item.id}
              className={`nav-item${page === item.id ? " active" : ""}`}
              onClick={() => setPage(item.id)}
            >
              {item.label}
            </button>
          ))}
        </nav>
        <div className="sidebar-footer">
          <span className="muted small">loopback admin · no login</span>
        </div>
      </aside>
      <main className="main">
        <header className="topbar">
          <div>
            <h1>{NAV.find((n) => n.id === page)?.label}</h1>
            <div className="muted small">
              {serverName}
              {version ? ` · v${version}` : ""}
            </div>
          </div>
          {banner && (
            <div className="banner error">
              <span>{banner}</span>
              <button className="btn subtle" onClick={() => setBanner("")}>
                Dismiss
              </button>
            </div>
          )}
        </header>
        <div className="content">
          {page === "overview" && <OverviewPage overview={overview} workers={workers} />}
          {page === "projects" && (
            <ProjectsModelsPage
              projects={projects}
              models={models}
              busy={busy}
              onSaveProject={async (form, id, revision) => {
                const payload = buildProjectPayload(form);
                return run(async () => {
                  if (id && revision !== undefined) {
                    await api.projects.update(id, { ...payload, revision });
                  } else {
                    await api.projects.create({ ...payload, id: form.id.trim() });
                  }
                });
              }}
              onDeleteProject={async (project) => {
                await run(async () => {
                  await api.projects.remove(project.id, project.revision);
                });
              }}
              onSaveModel={async (form, alias, revision) => {
                const payload = buildModelPayload(form);
                return run(async () => {
                  if (alias && revision !== undefined) {
                    await api.models.update(alias, { ...payload, revision });
                  } else {
                    await api.models.create({ ...payload, alias: form.alias.trim() });
                  }
                });
              }}
              onDeleteModel={async (model) => {
                await run(async () => {
                  await api.models.remove(model.alias, model.revision);
                });
              }}
            />
          )}
          {page === "pairing" && (
            <PairingPage
              pairing={pairing}
              devices={devices}
              busy={busy}
              createCode={async () => {
                await run(async () => {
                  await api.pairing.create();
                  await loadPairing();
                });
              }}
              revokeCode={async (code) => {
                await run(async () => {
                  await api.pairing.revoke(code);
                  await loadPairing();
                });
              }}
              revokeDevice={async (id) => {
                if (!window.confirm("Revoke this device? Its token stops working immediately.")) return;
                await run(async () => {
                  await api.devices.revoke(id);
                });
              }}
              disconnectDevice={async (id) => {
                await run(async () => {
                  await api.devices.disconnect(id);
                });
              }}
            />
          )}
          {page === "workers" && (
            <WorkersPage
              workers={workers}
              detail={workerDetail}
              selectedId={selectedWorkerId}
              busy={busy}
              onSelect={setSelectedWorkerId}
              onSteer={async (id, message) => {
                await run(async () => {
                  await api.workers.steer(id, message);
                });
              }}
              onAbort={async (id) => {
                await run(async () => {
                  await api.workers.abort(id);
                });
              }}
            />
          )}
          {page === "profiles" && (
            <ProfilesPage
              profiles={profiles}
              models={models}
              form={profileForm}
              busy={busy}
              setForm={setProfileForm}
              onNew={() => {
                const first = models[0];
                setProfileForm({
                  slug: "",
                  name: "",
                  intendedUse: "",
                  modelAlias: first?.alias ?? "",
                  effort: first?.defaultEffort ?? "",
                  prompt: "",
                });
              }}
              onEdit={(p) => {
                setProfileForm({ ...profileToForm(p), id: p.id, revision: p.revision, prompt: p.prompt });
              }}
              onCancel={() => setProfileForm(null)}
              onSave={async (payload: ProfilePayload, id?: string, revision?: number) => {
                const ok = await run(async () => {
                  if (id && revision !== undefined) {
                    await api.profiles.update(id, { ...payload, revision });
                  } else {
                    await api.profiles.create(payload);
                  }
                });
                if (ok) setProfileForm(null);
                return ok;
              }}
              onArchive={async (p) => {
                if (!window.confirm(`Archive profile "${p.name}"? Existing workers keep their snapshot.`)) return;
                await run(async () => {
                  await api.profiles.archive(p.id, p.revision);
                });
              }}
            />
          )}
          {page === "settings" && (
            <SettingsPage
              settings={settings}
              logs={logs}
              busy={busy}
              onRefresh={() => void run(async () => {})}
              onSave={async (payload: SettingsPayload) => await run(async () => {
                await api.settingsUpdate(payload);
              })}
            />
          )}
        </div>
      </main>
    </div>
  );
}

function OverviewPage({ overview, workers }: { overview: Overview | null; workers: Worker[] }) {
  if (!overview) return <div className="muted">Loading overview…</div>;
  const active = workers.filter((w) => isActiveStatus(w.status)).length;
  const cards = [
    { label: "Active workers", value: active },
    { label: "Total workers", value: overview.workers },
    { label: "Projects", value: overview.projects },
    { label: "Catalog models", value: overview.models },
    { label: "Profiles", value: overview.profiles },
    { label: "Connected devices", value: overview.connectedDevices },
  ];
  return (
    <div className="stack">
      <div className="stat-grid">
        {cards.map((c) => (
          <div className="card stat-card" key={c.label}>
            <div className="stat-value">{c.value}</div>
            <div className="muted small">{c.label}</div>
          </div>
        ))}
      </div>
      <div className="card">
        <h2>Workers by status</h2>
        <div className="chip-row">
          {["queued", "running", "idle", "failed", "interrupted", "cancelled", "dead"].map((s) => (
            <span key={s} className={`status-chip status-${s}`}>
              {s}: {overview.workersByStatus[s] ?? 0}
            </span>
          ))}
        </div>
      </div>
      <div className="card">
        <h2>Server & events</h2>
        <dl className="kv">
          <dt>Server name</dt>
          <dd>{overview.serverName}</dd>
          <dt>Version</dt>
          <dd>{overview.version}</dd>
          <dt>Started</dt>
          <dd>{formatTime(overview.startedAt)}</dd>
          <dt>Event epoch</dt>
          <dd className="mono">{overview.epoch}</dd>
          <dt>Head sequence</dt>
          <dd>{overview.headSeq}</dd>
          <dt>Oldest retained sequence</dt>
          <dd>{overview.oldestSeq}</dd>
          <dt>Event retention</dt>
          <dd>{overview.eventRetention} events</dd>
          <dt>Devices</dt>
          <dd>
            {overview.connectedDevices} connected · {overview.activeDevices} active · {overview.devices} total
          </dd>
          <dt>Profiles</dt>
          <dd>
            {overview.profiles} active · {overview.archivedProfiles} archived
          </dd>
        </dl>
      </div>
    </div>
  );
}

function ProjectsModelsPage(props: {
  projects: ProjectDetail[];
  models: AdminModel[];
  busy: boolean;
  onSaveProject: (form: ProjectFormState, id?: string, revision?: number) => Promise<boolean>;
  onDeleteProject: (project: ProjectDetail) => Promise<void>;
  onSaveModel: (form: ModelFormState, alias?: string, revision?: number) => Promise<boolean>;
  onDeleteModel: (model: AdminModel) => Promise<void>;
}) {
  const { projects, models, busy, onSaveProject, onDeleteProject, onSaveModel, onDeleteModel } = props;
  const [projectForm, setProjectForm] = useState<ProjectFormState | null>(null);
  const [projectError, setProjectError] = useState("");
  const [modelForm, setModelForm] = useState<ModelFormState | null>(null);
  const [modelError, setModelError] = useState("");

  const saveProject = async () => {
    if (!projectForm) return;
    const editing = projectForm.revision !== undefined;
    const msg = validateProjectForm(projectForm, editing);
    if (msg) {
      setProjectError(msg);
      return;
    }
    setProjectError("");
    const ok = await onSaveProject(projectForm, editing ? projectForm.id : undefined, projectForm.revision);
    if (ok) setProjectForm(null);
  };

  const saveModel = async () => {
    if (!modelForm) return;
    const editing = modelForm.revision !== undefined;
    const msg = validateModelForm(modelForm, editing);
    if (msg) {
      setModelError(msg);
      return;
    }
    setModelError("");
    const ok = await onSaveModel(modelForm, editing ? modelForm.alias : undefined, modelForm.revision);
    if (ok) setModelForm(null);
  };

  return (
    <div className="stack">
      <section className="card">
        <div className="card-head">
          <div>
            <h2>Projects</h2>
            <p className="muted small">
              Managed project roots and Worker limits, stored in SQLite. Device APIs never receive host paths. Workers run
              host omp's normal full tools inside the trusted host boundary.
            </p>
          </div>
          <button
            className="btn primary"
            onClick={() => {
              setProjectError("");
              setProjectForm({ id: "", name: "", root: "", maxWorkers: "2" });
            }}
            disabled={busy}
          >
            New project
          </button>
        </div>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>ID</th>
                <th>Name</th>
                <th>Root</th>
                <th>Workers</th>
                <th>Revision</th>
                <th>Actions</th>
              </tr>
            </thead>
            <tbody>
              {projects.map((p) => (
                <tr key={p.id}>
                  <td className="mono">{p.id}</td>
                  <td>{p.name}</td>
                  <td className="mono path">{p.root}</td>
                  <td>
                    {p.activeWorkers} / {p.maxWorkers}
                  </td>
                  <td>{p.revision}</td>
                  <ActionCell>
                    <button
                      className="btn subtle"
                      onClick={() => {
                        setProjectError("");
                        setProjectForm({ ...projectToForm(p), revision: p.revision });
                      }}
                      disabled={busy}
                    >
                      Edit
                    </button>
                    <button
                      className="btn danger"
                      onClick={() => {
                        if (!window.confirm(`Delete project "${p.name}"? Projects referenced by workers cannot be deleted.`)) return;
                        void onDeleteProject(p);
                      }}
                      disabled={busy}
                    >
                      Delete
                    </button>
                  </ActionCell>
                </tr>
              ))}
              {projects.length === 0 && (
                <tr>
                  <td colSpan={6} className="muted">
                    No projects configured.
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
        {projectForm && (
          <div className="inline-form">
            <h3>{projectForm.revision !== undefined ? "Edit project" : "New project"}</h3>
            <div className="form-grid">
              <label>
                ID
                <input
                  value={projectForm.id}
                  onChange={(e) => setProjectForm({ ...projectForm, id: e.target.value })}
                  disabled={projectForm.revision !== undefined}
                  placeholder="my-app"
                />
              </label>
              <label>
                Name
                <input
                  value={projectForm.name}
                  onChange={(e) => setProjectForm({ ...projectForm, name: e.target.value })}
                  placeholder="My App"
                />
              </label>
              <label>
                Root (absolute path)
                <input
                  value={projectForm.root}
                  onChange={(e) => setProjectForm({ ...projectForm, root: e.target.value })}
                  placeholder="/home/me/work/my-app"
                />
              </label>
              <label>
                Max workers
                <input
                  type="number"
                  min={1}
                  value={projectForm.maxWorkers}
                  onChange={(e) => setProjectForm({ ...projectForm, maxWorkers: e.target.value })}
                />
              </label>
            </div>
            {projectError && <div className="banner error">{projectError}</div>}
            <div className="form-actions">
              <button className="btn primary" onClick={() => void saveProject()} disabled={busy}>
                {projectForm.revision !== undefined ? "Save project" : "Create project"}
              </button>
              <button className="btn subtle" onClick={() => setProjectForm(null)} disabled={busy}>
                Cancel
              </button>
            </div>
          </div>
        )}
      </section>
      <section className="card">
        <div className="card-head">
          <div>
            <h2>Model catalog</h2>
            <p className="muted small">
              Non-secret model catalog stored in SQLite. Provider credentials stay only in the host omp configuration and
              environment.
            </p>
          </div>
          <button
            className="btn primary"
            onClick={() => {
              setModelError("");
              setModelForm({
                alias: "",
                name: "",
                provider: "",
                modelId: "",
                efforts: "",
                defaultEffort: "",
              });
            }}
            disabled={busy}
          >
            New model
          </button>
        </div>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Alias</th>
                <th>Name</th>
                <th>Provider / modelId</th>
                <th>Efforts</th>
                <th>Default effort</th>
                <th>Revision</th>
                <th>Actions</th>
              </tr>
            </thead>
            <tbody>
              {models.map((m) => (
                <tr key={m.alias}>
                  <td className="mono">{m.alias}</td>
                  <td>{m.name}</td>
                  <td className="mono">
                    {m.provider}/{m.modelId}
                  </td>
                  <td>{m.efforts.length ? m.efforts.join(", ") : "model default only"}</td>
                  <td>{m.defaultEffort || "model default"}</td>
                  <td>{m.revision}</td>
                  <ActionCell>
                    <button
                      className="btn subtle"
                      onClick={() => {
                        setModelError("");
                        setModelForm({
                          alias: m.alias,
                          name: m.name,
                          provider: m.provider,
                          modelId: m.modelId,
                          efforts: m.efforts.join(", "),
                          defaultEffort: m.defaultEffort,
                          revision: m.revision,
                        });
                      }}
                      disabled={busy}
                    >
                      Edit
                    </button>
                    <button
                      className="btn danger"
                      onClick={() => {
                        if (!window.confirm(`Delete model "${m.alias}"? Models referenced by profiles or workers cannot be deleted.`)) return;
                        void onDeleteModel(m);
                      }}
                      disabled={busy}
                    >
                      Delete
                    </button>
                  </ActionCell>
                </tr>
              ))}
              {models.length === 0 && (
                <tr>
                  <td colSpan={7} className="muted">
                    No models configured.
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
        {modelForm && (
          <div className="inline-form">
            <h3>{modelForm.revision !== undefined ? "Edit model" : "New model"}</h3>
            <div className="form-grid">
              <label>
                Alias
                <input
                  value={modelForm.alias}
                  onChange={(e) => setModelForm({ ...modelForm, alias: e.target.value })}
                  disabled={modelForm.revision !== undefined}
                  placeholder="deepseek-v4.1-flash"
                />
              </label>
              <label>
                Name
                <input
                  value={modelForm.name}
                  onChange={(e) => setModelForm({ ...modelForm, name: e.target.value })}
                  placeholder="DeepSeek V4.1 Flash"
                />
              </label>
              <label>
                Provider
                <input
                  value={modelForm.provider}
                  onChange={(e) => setModelForm({ ...modelForm, provider: e.target.value })}
                  placeholder="opencode-go"
                />
              </label>
              <label>
                Model ID
                <input
                  value={modelForm.modelId}
                  onChange={(e) => setModelForm({ ...modelForm, modelId: e.target.value })}
                  placeholder="deepseek-v4.1-flash"
                />
              </label>
              <label>
                Efforts (comma-separated)
                <input
                  value={modelForm.efforts}
                  onChange={(e) => setModelForm({ ...modelForm, efforts: e.target.value })}
                  placeholder="low, high, max"
                />
              </label>
              <label>
                Default effort
                <select
                  value={modelForm.defaultEffort}
                  onChange={(e) => setModelForm({ ...modelForm, defaultEffort: e.target.value })}
                >
                  <option value="">Model default</option>
                  {parseEfforts(modelForm.efforts).map((e) => (
                    <option key={e} value={e}>
                      {e}
                    </option>
                  ))}
                </select>
              </label>
            </div>
            {modelError && <div className="banner error">{modelError}</div>}
            <div className="form-actions">
              <button className="btn primary" onClick={() => void saveModel()} disabled={busy}>
                {modelForm.revision !== undefined ? "Save model" : "Create model"}
              </button>
              <button className="btn subtle" onClick={() => setModelForm(null)} disabled={busy}>
                Cancel
              </button>
            </div>
          </div>
        )}
      </section>
    </div>
  );
}

export function PairingPage(props: {
  pairing: PairingList | null;
  devices: Device[];
  busy: boolean;
  createCode: () => Promise<void>;
  revokeCode: (code: string) => Promise<void>;
  revokeDevice: (id: string) => Promise<void>;
  disconnectDevice: (id: string) => Promise<void>;
}) {
  const { pairing, devices, busy, createCode, revokeCode, revokeDevice, disconnectDevice } = props;
  return (
    <div className="stack">
      <section className="card">
        <div className="card-head">
          <div>
            <h2>Pair a new device</h2>
            <p className="muted small">
              Codes are one-time and expire. The QR contains only the plaintext HTTP origin, one-time code, and server name.
              Device pairing and API traffic are plaintext HTTP, so use Collab only on a trusted LAN. Model credentials are
              never part of pairing.
            </p>
          </div>
          <button className="btn primary" onClick={() => void createCode()} disabled={busy}>
            Generate pairing code
          </button>
        </div>
        {pairing && (
          <div className="pairing-meta">
            <span>
              Origin: <span className="mono">{pairing.origin}</span>
            </span>
            <span>Active codes: {pairing.codes.length}</span>
          </div>
        )}
        <div className="pairing-grid">
          {(pairing?.codes ?? []).map((c) => (
            <div className="pair-card" key={c.code}>
              <img src={c.qrPngDataUrl} alt={`QR code for pairing code ${c.code}`} width={220} height={220} />
              <div className="pair-info">
                <div className="mono pair-code">{c.code}</div>
                <div className="muted small">Expires {formatTime(c.expiresAt)}</div>
                <div className="muted small">Server: {c.payload.name}</div>
                <div className="muted small pair-origin">
                  Origin: <span className="mono">{c.payload.origin}</span>
                </div>
                <div className="pair-actions">
                  <button className="btn danger" onClick={() => void revokeCode(c.code)} disabled={busy}>
                    Revoke code
                  </button>
                </div>
              </div>
            </div>
          ))}
          {(!pairing || pairing.codes.length === 0) && (
            <div className="muted">No active pairing codes. Generate one to show a QR code for the Android app.</div>
          )}
        </div>
      </section>
      <section className="card">
        <h2>Devices</h2>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Name</th>
                <th>Status</th>
                <th>Created</th>
                <th>Last seen</th>
                <th>Actions</th>
              </tr>
            </thead>
            <tbody>
              {devices.map((d) => (
                <tr key={d.id}>
                  <td>
                    <div>{d.name}</div>
                    <div className="mono muted small">{d.id}</div>
                  </td>
                  <td>
                    {d.revokedAt ? (
                      <span className="status-chip status-cancelled">revoked</span>
                    ) : d.connected ? (
                      <span className="status-chip status-running">connected</span>
                    ) : (
                      <span className="status-chip status-idle">offline</span>
                    )}
                  </td>
                  <td>{formatTime(d.createdAt)}</td>
                  <td>{formatTime(d.lastSeenAt)}</td>
                  <ActionCell>
                    {!d.revokedAt && (
                      <>
                        <button className="btn subtle" onClick={() => void disconnectDevice(d.id)} disabled={busy}>
                          Disconnect
                        </button>
                        <button className="btn danger" onClick={() => void revokeDevice(d.id)} disabled={busy}>
                          Revoke
                        </button>
                      </>
                    )}
                    {d.revokedAt && <span className="muted small">revoked {formatTime(d.revokedAt)}</span>}
                  </ActionCell>
                </tr>
              ))}
              {devices.length === 0 && (
                <tr>
                  <td colSpan={5} className="muted">
                    No paired devices yet.
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
      </section>
    </div>
  );
}

function statusClass(status: string): string {
  return `status-chip status-${status}`;
}

function WorkersPage(props: {
  workers: Worker[];
  detail: WorkerDetail | null;
  selectedId: string;
  busy: boolean;
  onSelect: (id: string) => void;
  onSteer: (id: string, message: string) => Promise<void>;
  onAbort: (id: string) => Promise<void>;
}) {
  const { workers, detail, selectedId, busy, onSelect, onSteer, onAbort } = props;
  const [steerMessage, setSteerMessage] = useState("");
  const selected = detail?.worker ?? workers.find((w) => w.id === selectedId) ?? null;
  const running = selected?.status === "running";

  useEffect(() => {
    setSteerMessage("");
  }, [selectedId]);

  return (
    <div className="stack">
      <section className="card">
        <h2>Workers</h2>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Task</th>
                <th>Status</th>
                <th>Project</th>
                <th>Model</th>
                <th>Turn</th>
                <th>Updated</th>
              </tr>
            </thead>
            <tbody>
              {workers.map((w) => (
                <tr
                  key={w.id}
                  className={`clickable${selectedId === w.id ? " selected" : ""}`}
                  onClick={() => onSelect(w.id)}
                >
                  <td>
                    <div>{w.name}</div>
                    <div className="mono muted small">{w.id}</div>
                  </td>
                  <td>
                    <span className={statusClass(w.status)}>{w.status}</span>
                  </td>
                  <td>{w.projectId}</td>
                  <td>
                    {w.modelName} <span className="muted small">({effectiveEffortLabel(w.effort)})</span>
                  </td>
                  <td>{w.turn}</td>
                  <td>{formatTime(w.updatedAt)}</td>
                </tr>
              ))}
              {workers.length === 0 && (
                <tr>
                  <td colSpan={6} className="muted">
                    No workers yet. Create one from the paired Android app.
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
      </section>
      {selected && (
        <section className="card worker-detail">
          <div className="card-head">
            <div>
              <h2>{selected.name}</h2>
              <div className="mono muted small">{selected.id}</div>
            </div>
            <span className={statusClass(selected.status)}>{selected.status}</span>
          </div>
          <dl className="kv">
            <dt>Project</dt>
            <dd>{selected.projectId}</dd>
            <dt>Profile</dt>
            <dd>
              {selected.profileId} (revision {selected.profileRevision})
            </dd>
            <dt>Model</dt>
            <dd>
              {selected.modelName} · {selected.modelAlias} · effort {effectiveEffortLabel(selected.effort)}
            </dd>
            <dt>Turn</dt>
            <dd>{selected.turn}</dd>
            <dt>Current activity</dt>
            <dd>{selected.currentActivity || "—"}</dd>
            <dt>Brief</dt>
            <dd className="pre">{selected.brief}</dd>
            <dt>Created / updated</dt>
            <dd>
              {formatTime(selected.createdAt)} / {formatTime(selected.updatedAt)}
            </dd>
            <dt>Error</dt>
            <dd className={selected.error ? "error-text" : "muted"}>{selected.error || "—"}</dd>
            <dt>Result</dt>
            <dd>{selected.result ? <pre className="result">{selected.result}</pre> : <span className="muted">—</span>}</dd>
            <dt>Changed paths</dt>
            <dd>
              {selected.changedPaths.length ? (
                <ul className="plain-list mono">
                  {selected.changedPaths.map((p) => (
                    <li key={p}>{p}</li>
                  ))}
                </ul>
              ) : (
                <span className="muted">[]</span>
              )}
            </dd>
            <dt>Test evidence</dt>
            <dd>
              {selected.testEvidence.length ? (
                <ul className="plain-list">
                  {selected.testEvidence.map((t, i) => (
                    <li key={i}>{t}</li>
                  ))}
                </ul>
              ) : (
                <span className="muted">[]</span>
              )}
            </dd>
            <dt>Steers</dt>
            <dd>
              {detail?.steers.length ? (
                <ul className="plain-list">
                  {detail.steers.map((s) => (
                    <li key={s.requestId}>
                      <span className="mono small">{s.requestId}</span> — {s.message}{" "}
                      <span className={s.appliedAt ? "status-chip status-running" : "status-chip status-queued"}>
                        {s.appliedAt ? `applied ${formatTime(s.appliedAt)}` : "accepted, not applied yet"}
                      </span>
                    </li>
                  ))}
                </ul>
              ) : (
                <span className="muted">No steers.</span>
              )}
            </dd>
          </dl>
          <div className="action-grid">
            <div className="action-card">
              <h3>Steer running task</h3>
              <p className="muted small">
                Uses native omp steer. A successful send means accepted/queued; it is marked applied only when the steering user
                message event appears.
              </p>
              <textarea
                rows={2}
                value={steerMessage}
                onChange={(e) => setSteerMessage(e.target.value)}
                placeholder="Correction for the running worker"
                disabled={!running || busy}
              />
              <button
                className="btn primary"
                disabled={!running || busy || !steerMessage.trim()}
                onClick={() => void onSteer(selected.id, steerMessage.trim())}
              >
                Send steer
              </button>
            </div>
            <div className="action-card">
              <h3>Abort</h3>
              <p className="muted small">Stops the current run. Already stopped workers are returned unchanged.</p>
              <button
                className="btn danger"
                disabled={busy || (selected.status !== "running" && selected.status !== "queued")}
                onClick={() => void onAbort(selected.id)}
              >
                Abort worker
              </button>
            </div>
          </div>
        </section>
      )}
    </div>
  );
}

function ProfilesPage(props: {
  profiles: Profile[];
  models: AdminModel[];
  form: ProfileFormState | null;
  busy: boolean;
  setForm: (f: ProfileFormState | null) => void;
  onNew: () => void;
  onEdit: (p: Profile) => void;
  onCancel: () => void;
  onSave: (payload: ProfilePayload, id?: string, revision?: number) => Promise<boolean>;
  onArchive: (p: Profile) => Promise<void>;
}) {
  const { profiles, models, form, busy, setForm, onNew, onEdit, onCancel, onSave, onArchive } = props;
  const [formError, setFormError] = useState("");
  const selectedModel = models.find((m) => m.alias === form?.modelAlias);

  useEffect(() => {
    setFormError("");
  }, [form?.id]);

  const save = async () => {
    if (!form) return;
    const msg = validateProfileForm(form, models);
    if (msg) {
      setFormError(msg);
      return;
    }
    setFormError("");
    await onSave(buildProfilePayload(form), form.id, form.revision);
  };

  return (
    <div className="stack">
      <section className="card">
        <div className="card-head">
          <div>
            <h2>Profiles</h2>
            <p className="muted small">
              Profile edits affect only newly created workers. Existing workers keep their snapshotted prompt, model, and effort.
              Stored prompts are read-only here and are preserved by every Admin save.
            </p>
          </div>
          <button className="btn primary" onClick={onNew} disabled={busy || models.length === 0}>
            New profile
          </button>
        </div>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Name</th>
                <th>Model</th>
                <th>Effort</th>
                <th>Revision</th>
                <th>Status</th>
                <th>Actions</th>
              </tr>
            </thead>
            <tbody>
              {profiles.map((p) => (
                <tr key={p.id}>
                  <td>
                    <div>{p.name}</div>
                    <div className="mono muted small">{p.slug}</div>
                  </td>
                  <td className="mono">{p.modelAlias}</td>
                  <td>{effectiveEffortLabel(p.effort)}</td>
                  <td>{p.revision}</td>
                  <td>
                    {p.archived ? (
                      <span className="status-chip status-cancelled">archived</span>
                    ) : (
                      <span className="status-chip status-idle">active</span>
                    )}
                  </td>
                  <ActionCell>
                    {!p.archived && (
                      <>
                        <button className="btn subtle" onClick={() => onEdit(p)} disabled={busy}>
                          Edit
                        </button>
                        <button className="btn danger" onClick={() => void onArchive(p)} disabled={busy}>
                          Archive
                        </button>
                      </>
                    )}
                  </ActionCell>
                </tr>
              ))}
              {profiles.length === 0 && (
                <tr>
                  <td colSpan={6} className="muted">
                    No profiles yet. Create a profile to get started.
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
      </section>
      {form && (
        <section className="card">
          <h2>{form.id ? "Edit profile" : "New profile"}</h2>
          <div className="form-grid">
            <label>
              Name
              <input value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} placeholder="Code reviewer" />
            </label>
            <label>
              Slug (optional)
              <input value={form.slug} onChange={(e) => setForm({ ...form, slug: e.target.value })} placeholder="code-reviewer" />
            </label>
            <label>
              Intended use
              <input
                value={form.intendedUse}
                onChange={(e) => setForm({ ...form, intendedUse: e.target.value })}
                placeholder="Reviews changes and runs focused checks"
              />
            </label>
            <label>
              Model
              <select
                value={form.modelAlias}
                onChange={(e) => {
                  const alias = e.target.value;
                  const m = models.find((x) => x.alias === alias);
                  const nextEffort = m && m.efforts.includes(form.effort) ? form.effort : m?.defaultEffort ?? "";
                  setForm({ ...form, modelAlias: alias, effort: nextEffort });
                }}
              >
                {models.map((m) => (
                  <option key={m.alias} value={m.alias}>
                    {m.name} ({m.alias})
                  </option>
                ))}
              </select>
            </label>
            <label>
              Effort
              <select value={form.effort} onChange={(e) => setForm({ ...form, effort: e.target.value })}>
                <option value="">Model default{selectedModel?.defaultEffort ? ` (${selectedModel.defaultEffort})` : ""}</option>
                {effortOptions(selectedModel).map((e) => (
                  <option key={e} value={e}>
                    {e}
                  </option>
                ))}
              </select>
            </label>
            <label className="span-2">
              Stored prompt (read-only)
              <textarea
                rows={5}
                value={form.prompt ?? ""}
                readOnly
                placeholder={
                  form.id
                    ? "No stored prompt."
                    : "New profiles start with an empty prompt. Prompts are managed via the seed/API and are preserved by Admin edits."
                }
              />
            </label>
          </div>
          <p className="muted small">
            Profile prompts are read-only in the Admin UI. Saving this form omits the prompt, so the server preserves the stored
            prompt unchanged.
          </p>
          {formError && <div className="banner error">{formError}</div>}
          <div className="form-actions">
            <button className="btn primary" onClick={() => void save()} disabled={busy}>
              {form.id ? "Save changes" : "Create profile"}
            </button>
            <button className="btn subtle" onClick={onCancel} disabled={busy}>
              Cancel
            </button>
          </div>
        </section>
      )}
    </div>
  );
}

function SettingsPage(props: {
  settings: Settings | null;
  logs: LogEntry[];
  busy: boolean;
  onRefresh: () => void;
  onSave: (payload: SettingsPayload) => Promise<boolean>;
}) {
  const { settings, logs, busy, onRefresh, onSave } = props;
  const [form, setForm] = useState<SettingsFormValues | null>(null);
  const [formError, setFormError] = useState("");

  useEffect(() => {
    if (!settings) return;
    setForm(settingsToForm(settings));
    setFormError("");
  }, [settings?.revision]);

  if (!settings) return <div className="muted">Loading settings…</div>;
  const current = form ?? settingsToForm(settings);

  const save = async () => {
    const msg = validateSettingsForm(current);
    if (msg) {
      setFormError(msg);
      return;
    }
    setFormError("");
    await onSave(buildSettingsPayload(current));
  };

  return (
    <div className="stack">
      <section className="card">
        <div className="card-head">
          <div>
            <h2>Server settings</h2>
            <p className="muted small">
              Stored in SQLite and editable here. Changes apply immediately. This Admin UI is loopback-only and has no login or
              admin token.
            </p>
          </div>
          <button className="btn subtle" onClick={onRefresh} disabled={busy}>
            Refresh
          </button>
        </div>
        <div className="form-grid">
          <label>
            Server name
            <input
              value={current.serverName}
              onChange={(e) => setForm({ ...current, serverName: e.target.value })}
            />
          </label>
          <label>
            Public origin (plaintext http:// on LAN)
            <input
              value={current.publicOrigin}
              onChange={(e) => setForm({ ...current, publicOrigin: e.target.value })}
              placeholder="http://192.168.1.20:7443"
            />
          </label>
          <label>
            omp binary path
            <input
              value={current.ompPath}
              onChange={(e) => setForm({ ...current, ompPath: e.target.value })}
              placeholder="omp"
            />
          </label>
        </div>
        <h3 className="section-title">Limits</h3>
        <div className="limits-grid">
          {Object.entries(current.limits).map(([key, value]) => (
            <label key={key} className="limit-item">
              <span className="muted small">{key}</span>
              <input
                type="number"
                min={1}
                value={value}
                onChange={(e) => setForm({ ...current, limits: { ...current.limits, [key]: e.target.value } })}
              />
            </label>
          ))}
        </div>
        {formError && <div className="banner error">{formError}</div>}
        <div className="form-actions">
          <button className="btn primary" onClick={() => void save()} disabled={busy}>
            Save settings
          </button>
          <span className="muted small">Revision {settings.revision}</span>
        </div>
      </section>
      <section className="card">
        <h2>Runtime (read-only)</h2>
        <dl className="kv">
          <dt>Version</dt>
          <dd>{settings.version}</dd>
          <dt>Device listen</dt>
          <dd className="mono">{settings.listen}</dd>
          <dt>Admin listen</dt>
          <dd className="mono">{settings.adminListen}</dd>
          <dt>Public origin</dt>
          <dd className="mono break">{settings.publicOrigin}</dd>
          <dt>Data dir</dt>
          <dd className="mono break">{settings.dataDir}</dd>
          <dt>Event epoch / head</dt>
          <dd className="mono">
            {settings.epoch} / {settings.headSeq}
          </dd>
          <dt>Started</dt>
          <dd>{formatTime(settings.startedAt)}</dd>
        </dl>
      </section>
      <section className="card">
        <h2>Logs</h2>
        <p className="muted small">Recent server logs, newest last. Secrets are never logged and common token shapes are redacted.</p>
        <div className="log-list">
          {logs.map((l) => (
            <div className="log-line" key={l.id}>
              <span className="muted small mono">{formatTime(l.ts)}</span>
              <span className={`log-level level-${l.level}`}>{l.level}</span>
              <span className="mono small">{l.source}</span>
              <span className="log-message">{l.message}</span>
            </div>
          ))}
          {logs.length === 0 && <div className="muted">No logs yet.</div>}
        </div>
      </section>
    </div>
  );
}
