import { useCallback, useEffect, useState } from "react";
import { api, ApiError, type ProfilePayload } from "./api";
import {
  effectiveEffortLabel,
  effortOptions,
  formatTime,
  isActiveStatus,
  profileToForm,
  validateProfileForm,
  type ProfileFormValues,
} from "./lib";
import type {
  AdminModel,
  Device,
  LogEntry,
  Overview,
  PairingList,
  Profile,
  ProjectDetail,
  SessionInfo,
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

export default function App() {
  const [session, setSession] = useState<SessionInfo | null>(null);
  const [bootError, setBootError] = useState("");
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    let alive = true;
    api
      .session()
      .then((info) => {
        if (alive) setSession(info);
      })
      .catch((err) => {
        if (alive) setBootError(errorMessage(err));
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => {
      alive = false;
    };
  }, []);

  if (loading) return <div className="center-shell">Loading collab admin…</div>;
  if (bootError) {
    return (
      <div className="center-shell">
        <div className="card error-card">
          <h1>Unable to reach collab server</h1>
          <p>{bootError}</p>
        </div>
      </div>
    );
  }
  if (!session) return null;
  if (!session.authenticated) {
    return (
      <LoginScreen
        session={session}
        onAuthenticated={async () => {
          const info = await api.session();
          setSession(info);
        }}
      />
    );
  }
  return (
    <AdminShell
      session={session}
      onSignedOut={() => setSession({ ...session, authenticated: false })}
    />
  );
}

function LoginScreen({ session, onAuthenticated }: { session: SessionInfo; onAuthenticated: () => Promise<void> }) {
  const [token, setToken] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!token.trim()) {
      setError("Enter the admin token.");
      return;
    }
    setBusy(true);
    setError("");
    try {
      await api.login(token.trim());
      await onAuthenticated();
    } catch (err) {
      setError(errorMessage(err));
    } finally {
      setBusy(false);
    }
  };
  return (
    <div className="center-shell">
      <form className="card login-card" onSubmit={submit}>
        <div className="brand-mark">collab</div>
        <h1>Admin sign in</h1>
        <p className="muted">
          {session.serverName} requires an admin token. This token is separate from device pairing tokens.
        </p>
        <label>
          Admin token
          <input
            type="password"
            autoComplete="current-password"
            value={token}
            onChange={(e) => setToken(e.target.value)}
            placeholder="Enter admin token"
          />
        </label>
        {error && <div className="banner error">{error}</div>}
        <button className="btn primary" type="submit" disabled={busy}>
          {busy ? "Signing in…" : "Sign in"}
        </button>
      </form>
    </div>
  );
}

function AdminShell({ session, onSignedOut }: { session: SessionInfo; onSignedOut: () => void }) {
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
  const [profileForm, setProfileForm] = useState<(ProfileFormValues & { id?: string; revision?: number }) | null>(null);

  const handleErr = useCallback(
    (err: unknown) => {
      if (err instanceof ApiError && err.status === 401 && session.mode === "token") {
        onSignedOut();
        return;
      }
      setBanner(errorMessage(err));
    },
    [session.mode, onSignedOut],
  );

  const loadAll = useCallback(async () => {
    try {
      const [ov, prj, mods, profs, devs, wrk, st, lg] = await Promise.all([
        api.overview(),
        api.projects(),
        api.models(),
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

  const run = async (fn: () => Promise<void>) => {
    setBusy(true);
    setBanner("");
    try {
      await fn();
      await loadAll();
      if (page === "pairing") await loadPairing();
      if (selectedWorkerId) setWorkerDetail(await api.workers.get(selectedWorkerId));
    } catch (err) {
      handleErr(err);
    } finally {
      setBusy(false);
    }
  };

  const signOut = async () => {
    try {
      await api.logout();
    } catch {
      // The session is cleared client-side regardless.
    }
    onSignedOut();
  };

  return (
    <div className="app-shell">
      <aside className="sidebar">
        <div className="brand">
          <div className="brand-mark">collab</div>
          <div className="brand-sub">{session.serverName}</div>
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
          <span className="muted small">{session.mode === "loopback" ? "loopback admin" : "token admin"}</span>
          {session.mode === "token" && (
            <button className="btn subtle" onClick={signOut}>
              Sign out
            </button>
          )}
        </div>
      </aside>
      <main className="main">
        <header className="topbar">
          <div>
            <h1>{NAV.find((n) => n.id === page)?.label}</h1>
            <div className="muted small">
              {session.serverName} · v{session.version}
            </div>
          </div>
          {banner && (
            <div className="banner error">
              {banner}
              <button className="btn subtle" onClick={() => setBanner("")}>
                Dismiss
              </button>
            </div>
          )}
        </header>
        <div className="content">
          {page === "overview" && <OverviewPage overview={overview} workers={workers} />}
          {page === "projects" && <ProjectsModelsPage projects={projects} models={models} />}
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
              revokeCode={async (code: string) => {
                await run(async () => {
                  await api.pairing.revoke(code);
                  await loadPairing();
                });
              }}
              revokeDevice={async (id: string) => {
                if (!window.confirm("Revoke this device? Its token stops working immediately.")) return;
                await run(async () => {
                  await api.devices.revoke(id);
                });
              }}
              disconnectDevice={async (id: string) => {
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
              projects={projects}
              form={profileForm}
              busy={busy}
              setForm={setProfileForm}
               onNew={() => {
                 const first = models[0];
                 setProfileForm({
                  slug: "",
                  name: "",
                  intendedUse: "",
                  prompt: "",
                  modelAlias: first?.alias ?? "",
                  effort: first?.defaultEffort ?? "",
                  toolPolicy: "read_only",
                  defaultProjectId: "",
                });
              }}
               onEdit={(p) => {
                 setProfileForm({ ...profileToForm(p), id: p.id, revision: p.revision });
               }}
              onCancel={() => setProfileForm(null)}
              onSave={async (payload, id, revision) => {
                await run(async () => {
                  if (id && revision !== undefined) {
                    await api.profiles.update(id, { ...payload, revision });
                  } else {
                    await api.profiles.create(payload);
                  }
                  setProfileForm(null);
                });
              }}
              onArchive={async (p) => {
                if (!window.confirm(`Archive profile "${p.name}"? Existing workers keep their snapshot.`)) return;
                await run(async () => {
                  await api.profiles.archive(p.id, p.revision);
                });
              }}
            />
          )}
          {page === "settings" && <SettingsPage settings={settings} logs={logs} onRefresh={() => void run(async () => {})} />}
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

function ProjectsModelsPage({ projects, models }: { projects: ProjectDetail[]; models: AdminModel[] }) {
  return (
    <div className="stack">
      <section className="card">
        <h2>Projects</h2>
        <p className="muted small">
          Projects and roots are defined in the server configuration. Device APIs never receive host paths.
        </p>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>ID</th>
                <th>Name</th>
                <th>Root</th>
                <th>Allow write</th>
                <th>Workers</th>
                <th>Default profile</th>
              </tr>
            </thead>
            <tbody>
              {projects.map((p) => (
                <tr key={p.id}>
                  <td className="mono">{p.id}</td>
                  <td>{p.name}</td>
                  <td className="mono path">{p.root}</td>
                  <td>{p.allowWrite ? "yes" : "no (read-only)"}</td>
                  <td>
                    {p.activeWorkers} / {p.maxWorkers}
                  </td>
                  <td className="mono">{p.defaultProfileId || "—"}</td>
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
      </section>
      <section className="card">
        <h2>Model catalog</h2>
        <p className="muted small">Non-secret catalog. Model credentials live only in the host omp configuration/environment.</p>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Alias</th>
                <th>Name</th>
                <th>Provider / modelId</th>
                <th>Efforts</th>
                <th>Default effort</th>
                <th>Max tool policy</th>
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
                  <td>{m.maxToolPolicy}</td>
                </tr>
              ))}
              {models.length === 0 && (
                <tr>
                  <td colSpan={6} className="muted">
                    No models configured.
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

function PairingPage(props: {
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
              Codes are one-time and expire. The QR contains only the HTTPS origin, one-time code, server name, and TLS SPKI pin.
              Model credentials are never part of pairing.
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
            <span>
              SPKI: <span className="mono small">{pairing.spki}</span>
            </span>
          </div>
        )}
        <div className="pairing-grid">
          {(pairing?.codes ?? []).map((c) => (
            <div className="pair-card" key={c.code}>
              <img src={c.qrPngDataUrl} alt={`QR code for pairing code ${c.code}`} width={220} height={220} />
              <div className="pair-info">
                <div className="mono">{c.code}</div>
                <div className="muted small">Expires {formatTime(c.expiresAt)}</div>
                <div className="muted small">Server: {c.payload.name}</div>
                <button className="btn danger" onClick={() => void revokeCode(c.code)} disabled={busy}>
                  Revoke code
                </button>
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
                  <td className="actions">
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
                  </td>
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
                <th>Policy</th>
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
                  <td>{w.toolPolicy}</td>
                  <td>{w.turn}</td>
                  <td>{formatTime(w.updatedAt)}</td>
                </tr>
              ))}
              {workers.length === 0 && (
                <tr>
                  <td colSpan={7} className="muted">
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
            <dt>Tool policy</dt>
            <dd>{selected.toolPolicy}</dd>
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
  projects: ProjectDetail[];
  form: (ProfileFormValues & { id?: string; revision?: number }) | null;
  busy: boolean;
  setForm: (f: (ProfileFormValues & { id?: string; revision?: number }) | null) => void;
  onNew: () => void;
  onEdit: (p: Profile) => void;
  onCancel: () => void;
  onSave: (payload: ProfilePayload, id?: string, revision?: number) => Promise<void>;
  onArchive: (p: Profile) => Promise<void>;
}) {
  const { profiles, models, projects, form, busy, setForm, onNew, onEdit, onCancel, onSave, onArchive } = props;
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
    const payload: ProfilePayload = {
      slug: form.slug.trim(),
      name: form.name.trim(),
      intendedUse: form.intendedUse.trim(),
      prompt: form.prompt,
      modelAlias: form.modelAlias,
      effort: form.effort,
      toolPolicy: form.toolPolicy,
      defaultProjectId: form.defaultProjectId,
    };
    setFormError("");
    await onSave(payload, form.id, form.revision);
  };

  return (
    <div className="stack">
      <section className="card">
        <div className="card-head">
          <div>
            <h2>Profiles</h2>
            <p className="muted small">
              Profile edits affect only newly created workers. Existing workers keep their snapshotted prompt, model, effort, and
              tool policy.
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
                <th>Tool policy</th>
                <th>Default project</th>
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
                  <td>{p.toolPolicy}</td>
                  <td>{p.defaultProjectId || "—"}</td>
                  <td>{p.revision}</td>
                  <td>{p.archived ? <span className="status-chip status-cancelled">archived</span> : <span className="status-chip status-idle">active</span>}</td>
                  <td className="actions">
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
                  </td>
                </tr>
              ))}
              {profiles.length === 0 && (
                <tr>
                  <td colSpan={8} className="muted">
                    No profiles yet. Create a read-only profile to get started.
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
                placeholder="Reviews changes without editing files"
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
                  const nextPolicy = m && m.maxToolPolicy === "read_only" ? "read_only" : form.toolPolicy;
                  setForm({ ...form, modelAlias: alias, effort: nextEffort, toolPolicy: nextPolicy });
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
            <label>
              Tool policy
              <select
                value={form.toolPolicy}
                onChange={(e) => setForm({ ...form, toolPolicy: e.target.value })}
                disabled={selectedModel?.maxToolPolicy === "read_only"}
              >
                <option value="read_only">read_only (read, grep, glob)</option>
                <option value="read_write">read_write (read, grep, glob, edit, write, bash)</option>
              </select>
            </label>
            <label>
              Default project
              <select value={form.defaultProjectId} onChange={(e) => setForm({ ...form, defaultProjectId: e.target.value })}>
                <option value="">None</option>
                {projects.map((p) => (
                  <option key={p.id} value={p.id}>
                    {p.name} ({p.id})
                  </option>
                ))}
              </select>
            </label>
            <label className="span-2">
              Profile prompt (applied via omp --append-system-prompt)
              <textarea
                rows={5}
                value={form.prompt}
                onChange={(e) => setForm({ ...form, prompt: e.target.value })}
                placeholder="Additional system instructions for workers using this profile"
              />
            </label>
          </div>
          {selectedModel && (
            <p className="muted small">
              Model capability: max tool policy {selectedModel.maxToolPolicy}.{" "}
              {form.toolPolicy === "read_write" && "The selected project must also allow writes."}
            </p>
          )}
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

function SettingsPage({ settings, logs, onRefresh }: { settings: Settings | null; logs: LogEntry[]; onRefresh: () => void }) {
  if (!settings) return <div className="muted">Loading settings…</div>;
  return (
    <div className="stack">
      <section className="card">
        <div className="card-head">
          <h2>Settings (read-only from server.json)</h2>
          <button className="btn subtle" onClick={onRefresh}>
            Refresh
          </button>
        </div>
        <p className="muted small">
          Configuration is validated at startup. Admin tokens, device tokens, and model provider credentials are never exposed
          here. Restart the server after editing server.json.
        </p>
        <dl className="kv">
          <dt>Server name</dt>
          <dd>{settings.serverName}</dd>
          <dt>Version</dt>
          <dd>{settings.version}</dd>
          <dt>Listen</dt>
          <dd className="mono">{settings.listen}</dd>
          <dt>Public origin</dt>
          <dd className="mono">{settings.publicOrigin}</dd>
          <dt>Data dir</dt>
          <dd className="mono">{settings.dataDir}</dd>
          <dt>omp binary</dt>
          <dd className="mono">{settings.ompPath}</dd>
          <dt>Event epoch / head</dt>
          <dd className="mono">
            {settings.epoch} / {settings.headSeq}
          </dd>
          <dt>Admin mode</dt>
          <dd>
            {settings.admin.mode} · token configured: {settings.admin.tokenConfigured ? "yes" : "no"}
          </dd>
          <dt>Started</dt>
          <dd>{formatTime(settings.startedAt)}</dd>
        </dl>
      </section>
      <section className="card">
        <h2>TLS pinning</h2>
        <dl className="kv">
          <dt>SPKI pin (base64 SHA-256)</dt>
          <dd className="mono break">{settings.tls.spki}</dd>
          <dt>Certificate fingerprint (SHA-256)</dt>
          <dd className="mono break">{settings.tls.fingerprint}</dd>
          <dt>DNS SANs</dt>
          <dd className="mono break">{settings.tls.dnsNames.join(", ") || "—"}</dd>
          <dt>IP SANs</dt>
          <dd className="mono break">{settings.tls.ips.join(", ") || "—"}</dd>
          <dt>Validity</dt>
          <dd>
            {formatTime(settings.tls.notBefore)} → {formatTime(settings.tls.notAfter)}
          </dd>
          <dt>Certificate source</dt>
          <dd>{settings.tls.selfSigned ? "persistent self-signed (dataDir/tls)" : "configured certificate"}</dd>
        </dl>
      </section>
      <section className="card">
        <h2>Limits</h2>
        <div className="limits-grid">
          {Object.entries(settings.limits).map(([k, v]) => (
            <div key={k} className="limit-item">
              <span className="muted small">{k}</span>
              <span className="mono">{v}</span>
            </div>
          ))}
        </div>
      </section>
      <section className="card">
        <h2>Redacted logs</h2>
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
