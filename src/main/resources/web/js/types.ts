export type ModeId = "chat" | "image" | "edit" | "video" | "audio" | "tools";

export interface VeniceModel {
	id: string;
	name: string;
	category: string;
	subMode: string;
	modeKey: string;
	description: string;
	privacy: string;
	isPrivate: boolean;
	isE2EE: boolean;
	isTEE: boolean;
	capabilities: Record<string, unknown>;
	constraints: {
		aspect_ratios?: string[];
		durations?: string[];
		resolutions?: string[];
		audio?: boolean;
		audio_configurable?: boolean;
		video_input?: boolean;
		audio_input?: boolean;
		per_reference_audio?: boolean;
		[key: string]: unknown;
	};
	pricing: Record<string, unknown>;
	voices: string[];
	defaultVoice?: string;
	supportedFormats: string[];
	supportsCustomVoiceId: boolean;
	voiceCloning?: {
		mode?: string;
		accepted_formats?: string[];
		min_sample_seconds?: number;
		retention_days?: number;
	};
	traits: string[];
	extraSpec: Record<string, unknown>;
	deprecated: boolean;
	replacement?: string;
}

export interface CatalogSummary {
	source: string;
	total: number;
	updatedAtMs: number;
	counts: Record<string, number>;
	recommended: Record<string, string>;
}

export interface CatalogPayload {
	source: string;
	total: number;
	updatedAtMs: number;
	models: VeniceModel[];
	traits: Record<string, Record<string, string>>;
	compat: Record<string, Record<string, string>>;
	styles: string[];
	summary: CatalogSummary;
}

export interface ClonedVoice {
	model: string;
	id: string;
	label: string;
	createdAt: number;
}

export interface PrefsState {
	activeMode: ModeId;
	activeSubModes: Record<string, string>;
	models: Record<string, string>;
	recents: Record<string, string[]>;
	favorites: string[];
	ttsVoices: Record<string, string>;
	clonedVoices: ClonedVoice[];
	defaults: Record<string, Record<string, unknown>>;
	privacyOnly: boolean;
	autoCleanupRemote: boolean;
	maxUsdCap?: number;
}

export interface ApiKeyStatus {
	configured: boolean;
	source: string;
	hasEnvKey: boolean;
	hasSandoloKey: boolean;
	hasVeniceCliKey: boolean;
}

export interface ActiveJobInfo {
	id: string;
	cellId: number;
	mode: string;
	label: string;
	elapsedMs: number;
}

export interface DeprecationWarning {
	type: string;
	model?: string;
	replacement?: string;
	message: string;
}

export interface CellError {
	message: string;
	statusCode?: number;
	code?: string;
	creditsRefunded?: unknown;
	suggestedPrompt?: string;
	recommendedModel?: string;
}

export interface ImageOutputItem {
	mediaId: string;
	mediaUrl: string;
	filePath: string;
	fileName: string;
	sizeBytes: number;
	format: string;
}

export interface AttachmentItem {
	id: string;
	kind: "image" | "video" | "audio" | "file";
	name: string;
	role: "primary" | "end_image" | "ref_image" | "ref_video" | "ref_audio" | "style_ref";
	mediaId?: string;
	mediaUrl?: string;
	filePath?: string;
	cellId?: number;
	itemIndex?: number;
	url?: string;
}

export interface CellRecord {
	id: number;
	mode: string;
	subMode: string;
	model: string;
	prompt: string;
	status: "running" | "ok" | "error" | "cancelled";
	durationMs: number;
	timestampMs: number;
	view: Record<string, unknown>;
	error?: CellError;
	warnings?: DeprecationWarning[];
	parentCellId?: number;
	params?: Record<string, unknown>;
	pendingJob?: {
		kind: string;
		queueId: string;
		model: string;
		quoteUsd?: number;
		downloadUrl?: string;
	};
}

export interface InitResponse {
	ok: boolean;
	apiKey: ApiKeyStatus;
	outputsDir: string;
	prefs: PrefsState;
	catalog: CatalogPayload;
	history: string[];
	runningJobs: number;
	jobs: ActiveJobInfo[];
	cells: CellRecord[];
}

export interface CharacterItem {
	id: string;
	slug: string;
	name: string;
	description?: string | null;
	tags?: string[];
	adult?: boolean;
	featured?: boolean;
	modelId?: string;
	author?: string;
	webEnabled?: boolean;
	photoUrl?: string | null;
	stats?: { averageRating?: number; imports?: number; ratingCount?: number };
}
