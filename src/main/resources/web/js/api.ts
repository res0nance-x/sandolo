import {
	ApiKeyStatus,
	CatalogPayload,
	CellRecord,
	CharacterItem,
	InitResponse,
	PrefsState
} from "./types.js";

async function postJson<T>(url: string, body: unknown): Promise<T> {
	const res = await fetch(url, {
		method: "POST",
		headers: { "Content-Type": "application/json" },
		body: JSON.stringify(body)
	});
	return (await res.json()) as T;
}

export async function fetchInit(): Promise<InitResponse> {
	const res = await fetch("/api/init");
	return (await res.json()) as InitResponse;
}

export function refreshModels(): Promise<{ ok: boolean; catalog?: CatalogPayload; warnings?: string[]; error?: string }> {
	return postJson("/api/models/refresh", {});
}

export function updatePrefs(patch: Record<string, unknown>): Promise<{ ok: boolean; prefs?: PrefsState; error?: string }> {
	return postJson("/api/prefs", patch);
}

export function toggleFavoriteModel(modelId: string): Promise<{ ok: boolean; favorite?: boolean; prefs?: PrefsState }> {
	return postJson("/api/prefs/favorite", { modelId });
}

export function saveSettings(patch: Record<string, unknown>): Promise<{
	ok: boolean;
	apiKey?: ApiKeyStatus;
	outputsDir?: string;
	prefs?: PrefsState;
	error?: string;
}> {
	return postJson("/api/settings", patch);
}

export async function fetchBalance(): Promise<{
	ok: boolean;
	balance?: {
		canConsume?: boolean;
		consumptionCurrency?: string;
		balances?: { diem?: number | null; usd?: number | null };
		diemEpochAllocation?: number;
	};
	rateLimits?: Record<string, unknown>;
	error?: string;
}> {
	const res = await fetch("/api/balance");
	return (await res.json()) as {
		ok: boolean;
		balance?: {
			canConsume?: boolean;
			consumptionCurrency?: string;
			balances?: { diem?: number | null; usd?: number | null };
			diemEpochAllocation?: number;
		};
		rateLimits?: Record<string, unknown>;
		error?: string;
	};
}

export async function fetchCharacters(
	search: string,
	sortBy = "featured"
): Promise<{ ok: boolean; characters?: CharacterItem[]; error?: string }> {
	const qs = new URLSearchParams({ sortBy, limit: "40" });
	if (search.trim()) qs.set("search", search.trim());
	const res = await fetch(`/api/characters?${qs.toString()}`);
	return (await res.json()) as { ok: boolean; characters?: CharacterItem[]; error?: string };
}

export function fetchQuote(payload: {
	mode: string;
	subMode: string;
	model: string;
	prompt: string;
	params: Record<string, unknown>;
}): Promise<{ ok: boolean; quote?: number; error?: string }> {
	return postJson("/api/quote", payload);
}

export function uploadBase64File(payload: {
	name: string;
	dataBase64: string;
}): Promise<{
	ok: boolean;
	mediaId?: string;
	mediaUrl?: string;
	filePath?: string;
	name?: string;
	kind?: "image" | "video" | "audio" | "file";
	error?: string;
}> {
	return postJson("/api/upload", payload);
}

export function uploadLocalPath(localPath: string): Promise<{
	ok: boolean;
	mediaId?: string;
	mediaUrl?: string;
	filePath?: string;
	name?: string;
	kind?: "image" | "video" | "audio" | "file";
	error?: string;
}> {
	return postJson("/api/upload", { localPath });
}

export function requestCloneVoice(payload: {
	model: string;
	mediaId: string;
	label: string;
}): Promise<{ ok: boolean; voiceId?: string; model?: string; prefs?: PrefsState; error?: string }> {
	return postJson("/api/voice/clone", payload);
}

export function requestRun(payload: {
	mode: string;
	subMode: string;
	model: string;
	prompt: string;
	params: Record<string, unknown>;
	attachments: Array<Record<string, unknown>>;
	parentCellId?: number | null;
}): Promise<{ ok: boolean; cellId?: number; cleared?: boolean; error?: string }> {
	return postJson("/api/run", payload);
}

export function requestResumeJob(cellId: number): Promise<{ ok: boolean; error?: string }> {
	return postJson("/api/job/resume", { cellId });
}

export function requestCancel(cellId: number): Promise<{ ok: boolean }> {
	return postJson("/api/cancel", { cellId });
}

export async function fetchCell(cellId: number): Promise<{ ok: boolean; cell?: CellRecord; error?: string }> {
	const res = await fetch(`/api/cell?id=${encodeURIComponent(String(cellId))}`);
	return (await res.json()) as { ok: boolean; cell?: CellRecord; error?: string };
}

export function requestDeleteCell(cellId: number): Promise<{ ok: boolean }> {
	return postJson("/api/cell/delete", { cellId });
}

export function requestPopoutCell(cellId: number): Promise<{ ok: boolean; mode?: string; url?: string; error?: string }> {
	return postJson("/api/cell/popout", { cellId });
}

export function requestClear(): Promise<{ ok: boolean }> {
	return postJson("/api/clear", {});
}

export function requestOpenFile(payload: {
	mediaId?: string;
	filePath?: string;
	reveal?: boolean;
}): Promise<{ ok: boolean; error?: string }> {
	return postJson("/api/open-file", payload);
}

export function requestOpenUrl(url: string): Promise<{ ok: boolean; error?: string }> {
	return postJson("/api/open-url", { url });
}

export class SandoloSocket {
	private ws: WebSocket | null = null;
	private reconnectTimer: number | null = null;

	constructor(
		private readonly onEvent: (msg: Record<string, unknown>) => void,
		private readonly onStatus: (status: "connected" | "connecting" | "disconnected") => void
	) {}

	connect(): void {
		this.onStatus("connecting");
		const proto = location.protocol === "https:" ? "wss:" : "ws:";
		const socket = new WebSocket(`${proto}//${location.host}/ws`);
		this.ws = socket;

		socket.addEventListener("open", () => this.onStatus("connected"));
		socket.addEventListener("message", (ev) => {
			try {
				this.onEvent(JSON.parse(String(ev.data)) as Record<string, unknown>);
			} catch {
				// Ignore malformed frames
			}
		});
		socket.addEventListener("close", () => {
			this.onStatus("disconnected");
			this.scheduleReconnect();
		});
		socket.addEventListener("error", () => this.onStatus("disconnected"));
	}

	private scheduleReconnect(): void {
		if (this.reconnectTimer !== null) return;
		this.reconnectTimer = window.setTimeout(() => {
			this.reconnectTimer = null;
			this.connect();
		}, 1500);
	}
}
