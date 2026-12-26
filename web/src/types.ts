export interface Project {
  id: string;
  name: string;
  allowWrite: boolean;
}

export interface ProjectDetail extends Project {
  root: string;
  maxWorkers: number;
  defaultProfileId: string;
  activeWorkers: number;
}

export interface CatalogModel {
  alias: string;
  name: string;
  provider: string;
  modelId: string;
  efforts: string[];
  defaultEffort: string;
}

export interface AdminModel extends CatalogModel {
  maxToolPolicy: string;
}

export interface Profile {
  id: string;
  slug: string;
  name: string;
  intendedUse: string;
  prompt: string;
  modelAlias: string;
  effort: string;
  toolPolicy: string;
  defaultProjectId: string;
  revision: number;
  archived: boolean;
}

export interface Worker {
  id: string;
  projectId: string;
  profileId: string;
  profileRevision: number;
  name: string;
  modelAlias: string;
  modelName: string;
  effort: string;
  toolPolicy: string;
  brief: string;
  status: string;
  currentActivity: string;
  turn: number;
  createdAt: string;
  updatedAt: string;
  result: string;
  error: string;
  changedPaths: string[];
  testEvidence: string[];
}

export interface WorkerSteer {
  requestId: string;
  workerId: string;
  message: string;
  acceptedAt: string;
  appliedAt: string;
}

export interface Device {
  id: string;
  name: string;
  createdAt: string;
  lastSeenAt: string;
  revokedAt: string;
  connected: boolean;
}

export interface PairingPayload {
  v: number;
  origin: string;
  code: string;
  spki: string;
  name: string;
}

export interface PairingView {
  code: string;
  expiresAt: string;
  payload: PairingPayload;
  qrPayload: string;
  qrPngDataUrl: string;
}

export interface PairingList {
  serverName: string;
  origin: string;
  spki: string;
  codes: PairingView[];
}

export interface LogEntry {
  id: number;
  ts: string;
  level: string;
  source: string;
  message: string;
}

export interface Overview {
  serverName: string;
  version: string;
  startedAt: string;
  projects: number;
  models: number;
  profiles: number;
  archivedProfiles: number;
  workers: number;
  workersByStatus: Record<string, number>;
  devices: number;
  activeDevices: number;
  connectedDevices: number;
  epoch: string;
  headSeq: number;
  oldestSeq: number;
  eventRetention: number;
}

export interface TLSInfo {
  spki: string;
  fingerprint: string;
  dnsNames: string[];
  ips: string[];
  notBefore: string;
  notAfter: string;
  selfSigned: boolean;
}

export interface Settings {
  serverName: string;
  version: string;
  listen: string;
  publicOrigin: string;
  dataDir: string;
  ompPath: string;
  startedAt: string;
  epoch: string;
  headSeq: number;
  admin: { mode: string; tokenConfigured: boolean };
  tls: TLSInfo;
  projects: ProjectDetail[];
  models: AdminModel[];
  limits: Record<string, number>;
}

export interface SessionInfo {
  mode: string;
  authenticated: boolean;
  serverName: string;
  version: string;
}

export interface WorkerDetail {
  worker: Worker;
  steers: WorkerSteer[];
}
