import {
	fetchBalance,
	fetchCharacters,
	fetchInit,
	fetchQuote,
	refreshModels,
	requestCancel,
	requestClear,
	requestCloneVoice,
	requestDeleteCell,
	requestOpenFile,
	requestPopoutCell,
	requestResumeJob,
	requestRun,
	SandoloSocket,
	saveSettings,
	toggleFavoriteModel,
	updatePrefs,
	uploadBase64File
} from "./api.js";
import { renderMarkdown } from "./markdown.js";
import { ModelPicker } from "./model-picker.js";
import { paramsKeyFor, renderParamsDrawer } from "./params-panel.js";
import { buildCharacterCard, renderCellBody, renderRunningProgress } from "./renderers.js";
import {
	ApiKeyStatus,
	AttachmentItem,
	CatalogPayload,
	CellRecord,
	ModeId,
	PrefsState,
	VeniceModel
} from "./types.js";

const SUBMODES: Record<ModeId, Array<[string, string]>> = {
	chat: [["chat", "Chat"]],
	image: [["generate", "Generate"]],
	edit: [
		["edit", "Edit"],
		["multi_edit", "Multi-Edit"],
		["upscale", "Upscale"],
		["bg_remove", "BG Remove"]
	],
	video: [
		["t2v", "Text→Video"],
		["i2v", "Image→Video"],
		["r2v", "Ref→Video"],
		["v2v", "Edit / V2V"],
		["extend", "Extend"],
		["upscale", "Upscale / FX"]
	],
	audio: [
		["tts", "TTS"],
		["music", "Music / SFX"],
		["stt", "Transcribe"]
	],
	tools: [
		["search", "Search"],
		["scrape", "Scrape"],
		["parse", "Parse Doc"],
		["embed", "Embed"],
		["responses", "Responses"],
		["characters", "Characters"],
		["balance", "Balance"],
		["usage", "Usage"],
		["models", "Models"],
		["traits", "Traits"],
		["compat", "Compat"],
		["crypto", "Crypto RPC"]
	]
};

const SLASH_COMMANDS: Array<[string, string]> = [
	["/img", "Generate image"],
	["/edit", "Edit image"],
	["/multiedit", "Multi-image edit (1–3)"],
	["/upscale", "Upscale image 2x/4x"],
	["/bg", "Remove background"],
	["/vid", "Text-to-video"],
	["/i2v", "Image-to-video"],
	["/r2v", "Reference-to-video"],
	["/v2v", "Video-to-video"],
	["/extend", "Extend video"],
	["/vupscale", "Upscale video"],
	["/tts", "Text-to-speech"],
	["/music", "Music / SFX"],
	["/stt", "Transcribe audio/video"],
	["/search", "Web search (no LLM)"],
	["/scrape", "Scrape URL to MD"],
	["/parse", "Parse PDF/DOCX/TXT"],
	["/embed", "Embeddings"],
	["/responses", "Responses API"],
	["/characters", "Characters catalog"],
	["/balance", "Balance & limits"],
	["/usage", "Usage history"],
	["/models", "Search models"],
	["/traits", "Model traits"],
	["/compat", "Compat mapping"],
	["/crypto", "Crypto RPC networks"],
	["/help", "Show all commands"],
	["/clear", "Clear notebook"]
];

const EXAMPLES = [
	"Explain quantum entanglement simply",
	"/img Cinematic gondola in misty Venice at blue hour",
	"/balance",
	"/search latest Venice AI models",
	"/characters",
	"/models video",
	"/help"
];

// DOM refs
const appEl = document.getElementById("app")!;
const catalogPill = document.getElementById("catalog-pill")!;
const balancePill = document.getElementById("balance-pill") as HTMLButtonElement;
const wsStatusEl = document.getElementById("ws-status")!;
const cellCountEl = document.getElementById("cell-count")!;
const jobsBtn = document.getElementById("jobs-btn")!;
const charsBtn = document.getElementById("chars-btn")!;
const settingsBtn = document.getElementById("settings-btn")!;
const clearBtn = document.getElementById("clear-btn")!;
const notebookEl = document.getElementById("notebook")!;
const emptyStateEl = document.getElementById("empty-state")!;
const exampleChipsEl = document.getElementById("example-chips")!;
const cellsEl = document.getElementById("cells")!;
const modeTabsEl = document.getElementById("mode-tabs")!;
const submodePillsEl = document.getElementById("submode-pills")!;
const paramsToggleBtn = document.getElementById("params-toggle-btn") as HTMLButtonElement;
const paramsDrawer = document.getElementById("params-drawer")!;
const attachBtn = document.getElementById("attach-btn") as HTMLButtonElement;
const attachFileInput = document.getElementById("attach-file-input") as HTMLInputElement;
const attachmentsStrip = document.getElementById("attachments-strip")!;
const quoteBadge = document.getElementById("quote-badge")!;
const threadBadge = document.getElementById("thread-badge")!;
const smartHint = document.getElementById("smart-hint")!;
const promptSigil = document.getElementById("prompt-sigil")!;
const promptInput = document.getElementById("prompt-input") as HTMLTextAreaElement;
const runBtn = document.getElementById("run-btn") as HTMLButtonElement;
const outputsHint = document.getElementById("outputs-hint")!;
const slashPopup = document.getElementById("slash-popup")!;
const historyPopup = document.getElementById("history-popup")!;
const historySearchInput = document.getElementById("history-search-input") as HTMLInputElement;
const historyResults = document.getElementById("history-results")!;
const toastEl = document.getElementById("toast")!;
const lightboxEl = document.getElementById("lightbox")!;
const lightboxBackdrop = document.getElementById("lightbox-backdrop")!;
const lightboxImg = document.getElementById("lightbox-img") as HTMLImageElement;
const lightboxVideo = document.getElementById("lightbox-video") as HTMLVideoElement;
const lightboxCaption = document.getElementById("lightbox-caption")!;

// State
let catalog: CatalogPayload = { source: "empty", total: 0, updatedAtMs: 0, models: [], traits: {}, compat: {}, styles: [], summary: { source: "empty", total: 0, updatedAtMs: 0, counts: {}, recommended: {} } };
let prefs: PrefsState = { activeMode: "chat", activeSubModes: {}, models: {}, recents: {}, favorites: [], ttsVoices: {}, clonedVoices: [], defaults: {}, privacyOnly: false, autoCleanupRemote: true };
let apiKeyStatus: ApiKeyStatus = { configured: false, source: "none", hasEnvKey: false, hasSandoloKey: false, hasVeniceCliKey: false };
let outputsDir = "";
let activeMode: ModeId = "chat";
let activeSubMode = "chat";
let attachments: AttachmentItem[] = [];
let parentCellId: number | null = null;
let paramsOpen = false;
let history: string[] = [];
let historyIdx = -1;
let draftBeforeHistory = "";
let quoteTimer: number | null = null;
let slashSelectedIdx = 0;
let slashItems: Array<[string, string]> = [];
let toastTimer: number | null = null;
let cloneVoiceModeModel: string | null = null;

const cellRecords = new Map<number, CellRecord>();
const cellNodes = new Map<number, HTMLElement>();
const streamBuffers = new Map<number, { content: string; reasoning: string; timer: number | null }>();

const modelPicker = new ModelPicker(
	document.getElementById("model-picker-btn") as HTMLButtonElement,
	document.getElementById("model-picker-icon")!,
	document.getElementById("model-picker-label")!,
	document.getElementById("model-popup")!,
	document.getElementById("model-search-input") as HTMLInputElement,
	document.getElementById("model-privacy-toggle") as HTMLInputElement,
	document.getElementById("model-popup-list")!,
	{
		onSelect: (modeKey, modelId) => {
			prefs.models[modeKey] = modelId;
			void updatePrefs({ models: { [modeKey]: modelId } }).then((res) => {
				if (res.prefs) prefs = res.prefs;
				syncDockUI();
				scheduleQuote();
			});
			showToast(`Model → ${modelId}`);
		},
		onToggleFavorite: (modelId) => {
			void toggleFavoriteModel(modelId).then((res) => {
				if (res.prefs) prefs = res.prefs;
				syncDockUI();
			});
		},
		onTogglePrivacy: (privOnly) => {
			prefs.privacyOnly = privOnly;
			void updatePrefs({ privacyOnly: privOnly });
		}
	}
);

function showToast(msg: string): void {
	toastEl.textContent = msg;
	toastEl.classList.remove("hidden");
	if (toastTimer !== null) window.clearTimeout(toastTimer);
	toastTimer = window.setTimeout(() => toastEl.classList.add("hidden"), 2200);
}

function modeKeyFor(mode: ModeId, subMode: string): string | null {
	if (mode === "chat") return "chat";
	if (mode === "image") return "image";
	if (mode === "edit") {
		if (subMode === "bg_remove") return null;
		if (subMode === "upscale") return "image_upscale";
		return "image_edit";
	}
	if (mode === "video") return `video_${subMode}`;
	if (mode === "audio") return `audio_${subMode}`;
	if (mode === "tools") {
		if (subMode === "embed") return "embedding";
		if (subMode === "responses") return "chat";
		return null;
	}
	return null;
}

function modelsForModeKey(modeKey: string | null): VeniceModel[] {
	if (!modeKey) return [];
	return catalog.models.filter((m) => {
		if (modeKey === "image_edit") return m.category === "inpaint";
		if (modeKey === "image_upscale") return m.category === "upscale";
		return m.modeKey === modeKey;
	});
}

function activeModelId(modeKey: string | null): string {
	if (!modeKey) return "";
	const saved = prefs.models[modeKey];
	if (saved) return saved;
	return catalog.summary.recommended?.[modeKey] ?? modelsForModeKey(modeKey)[0]?.id ?? "";
}

function currentParams(): Record<string, unknown> {
	const pk = paramsKeyFor(activeMode, activeSubMode);
	const base = { ...(prefs.defaults?.[pk] ?? {}) };
	if (activeMode === "audio" && activeSubMode === "tts") {
		const mk = modeKeyFor(activeMode, activeSubMode);
		const mid = activeModelId(mk);
		const savedVoice = prefs.ttsVoices?.[mid];
		if (savedVoice) base.voice = savedVoice;
	}
	return base;
}

function syncDockUI(): void {
	// Mode tabs
	modeTabsEl.querySelectorAll(".mode-tab").forEach((btn) => {
		btn.classList.toggle("active", (btn as HTMLElement).dataset.mode === activeMode);
	});

	// Sub-mode pills
	submodePillsEl.textContent = "";
	const subs = SUBMODES[activeMode];
	if (subs.length > 1) {
		for (const [id, label] of subs) {
			const pill = document.createElement("button");
			pill.type = "button";
			pill.className = "submode-pill" + (id === activeSubMode ? " active" : "");
			pill.textContent = label;
			pill.addEventListener("click", () => switchMode(activeMode, id));
			submodePillsEl.appendChild(pill);
		}
	}

	const mk = modeKeyFor(activeMode, activeSubMode);
	const list = modelsForModeKey(mk);
	const selId = activeModelId(mk);
	const activeModel = list.find((m) => m.id === selId);
	modelPicker.setContext(mk, list, prefs, selId);

	// Sigil + Placeholder
	promptSigil.textContent = activeMode === "chat" ? "chat>" : `${activeSubMode}>`;
	const placeholders: Record<string, string> = {
		chat: "Message Venice, drop images/docs, reference @cell, or type / for commands...",
		generate: "Describe the image to generate...",
		edit: "Describe how to edit the attached image (or reference @N)...",
		multi_edit: "Describe how to combine/edit 1–3 attached images...",
		upscale: activeMode === "video" ? "Optional guidance (attach video or @N)..." : "Click Run to upscale attached/@N image...",
		bg_remove: "Click Run to remove background from attached/@N image...",
		t2v: "Describe the video scene and camera motion...",
		i2v: "Describe how to animate the attached/@N start frame...",
		r2v: "Describe the scene using @Image1 / reference clips...",
		v2v: "Describe how to transform the attached/@N video...",
		extend: "Describe what happens next in the attached/@N video...",
		tts: "Enter text to synthesize into speech...",
		music: "Describe the music track or sound effect...",
		stt: "Attach audio or MP4/WebM video (or @N), then click Run...",
		search: "Search query (uses Venice /augment/search, no LLM)...",
		scrape: "https://example.com/page",
		parse: "Attach PDF/DOCX/XLSX/TXT or enter a local file path...",
		embed: "Enter text to embed...",
		responses: "One-shot prompt for Venice Responses API (alpha)...",
		characters: "Filter characters (or leave blank for featured)...",
		balance: "Click Run to inspect USD/DIEM balance & rate limits...",
		usage: "Click Run to fetch recent billing usage history...",
		models: "Optional filter (e.g. video, flux, deepseek, e2ee)...",
		traits: "Click Run to view model traits mapping...",
		compat: "Click Run to view OpenAI compatibility mapping...",
		crypto: "Click Run to list Crypto RPC networks..."
	};
	promptInput.placeholder = placeholders[activeSubMode] ?? placeholders[activeMode] ?? "Enter prompt or /command...";

	// Smart hints
	const hints: string[] = [];
	if (activeMode === "chat" && attachments.some((a) => a.kind === "image") && activeModel && activeModel.capabilities.supportsVision === false) {
		hints.push("\u26A0 Selected chat model may not support vision");
	}
	if (activeModel?.isE2EE) {
		hints.push("\u{1F6E1} TEE mode (E2EE disabled)");
	}
	if (hints.length > 0) {
		smartHint.textContent = hints.join(" · ");
		smartHint.classList.remove("hidden");
	} else {
		smartHint.classList.add("hidden");
	}

	// Thread pill
	if (activeMode === "chat" && parentCellId !== null) {
		threadBadge.textContent = "";
		threadBadge.appendChild(document.createTextNode(`continuing @${parentCellId} `));
		const x = document.createElement("button");
		x.type = "button";
		x.className = "pill-x";
		x.textContent = "×";
		x.addEventListener("click", () => {
			parentCellId = null;
			syncDockUI();
		});
		threadBadge.appendChild(x);
		threadBadge.classList.remove("hidden");
	} else {
		threadBadge.classList.add("hidden");
	}

	// Params drawer
	if (paramsOpen) {
		paramsDrawer.classList.remove("hidden");
		paramsToggleBtn.classList.add("active");
		renderParamsDrawer(paramsDrawer, {
			mode: activeMode,
			subMode: activeSubMode,
			model: activeModel,
			catalog,
			prefs,
			onChange: (stateKey, patch, triggerQuote) => {
				if (stateKey === "__ttsVoice__") {
					prefs.ttsVoices = { ...prefs.ttsVoices, ...(patch as Record<string, string>) };
					void updatePrefs({ ttsVoices: patch });
				} else {
					prefs.defaults[stateKey] = { ...(prefs.defaults[stateKey] ?? {}), ...patch };
					void updatePrefs({ defaults: { [stateKey]: patch } });
				}
				if (triggerQuote) scheduleQuote();
			},
			onCloneVoice: (modelId) => {
				cloneVoiceModeModel = modelId;
				attachFileInput.click();
			}
		});
	} else {
		paramsDrawer.classList.add("hidden");
		paramsToggleBtn.classList.remove("active");
	}

	renderAttachmentsStrip();
	scheduleQuote();
}

function switchMode(mode: ModeId, subMode?: string): void {
	activeMode = mode;
	const subs = SUBMODES[mode];
	const nextSub = subMode && subs.some(([id]) => id === subMode)
		? subMode
		: prefs.activeSubModes?.[mode] && subs.some(([id]) => id === prefs.activeSubModes[mode])
			? prefs.activeSubModes[mode]
			: subs[0][0];
	activeSubMode = nextSub;
	prefs.activeMode = mode;
	prefs.activeSubModes[mode] = nextSub;
	if (mode !== "chat") parentCellId = null;
	void updatePrefs({ activeMode: mode, activeSubModes: { [mode]: nextSub } });
	syncDockUI();
}

function renderAttachmentsStrip(): void {
	attachmentsStrip.textContent = "";
	if (attachments.length === 0) {
		attachmentsStrip.classList.add("hidden");
		return;
	}
	attachmentsStrip.classList.remove("hidden");
	attachments.forEach((att, idx) => {
		const chip = document.createElement("div");
		chip.className = "att-chip";
		if (att.kind === "image" && att.mediaUrl) {
			const thumb = document.createElement("img");
			thumb.src = att.mediaUrl;
			thumb.alt = att.name;
			chip.appendChild(thumb);
		} else {
			const ico = document.createElement("span");
			ico.textContent = att.kind === "video" ? "\u{1F3AC}" : att.kind === "audio" ? "\u{1F3B5}" : "\u{1F4C4}";
			chip.appendChild(ico);
		}
		const name = document.createElement("span");
		name.className = "att-name";
		name.textContent = att.name;
		chip.appendChild(name);

		if (activeMode === "video") {
			const sel = document.createElement("select");
			sel.className = "att-role-select";
			const roles: Array<[AttachmentItem["role"], string]> =
				att.kind === "image"
					? [["primary", "start"], ["end_image", "end"], ["ref_image", "ref"]]
					: att.kind === "video"
						? [["primary", "source"], ["ref_video", "ref"]]
						: [["primary", "audio"], ["ref_audio", "ref"]];
			for (const [rv, rl] of roles) {
				const o = document.createElement("option");
				o.value = rv;
				o.textContent = rl;
				if (att.role === rv) o.selected = true;
				sel.appendChild(o);
			}
			sel.addEventListener("change", () => {
				att.role = sel.value as AttachmentItem["role"];
			});
			chip.appendChild(sel);
		}

		const rm = document.createElement("button");
		rm.type = "button";
		rm.className = "pill-x";
		rm.textContent = "×";
		rm.addEventListener("click", () => {
			attachments.splice(idx, 1);
			syncDockUI();
		});
		chip.appendChild(rm);
		attachmentsStrip.appendChild(chip);
	});
}

function addAttachmentSmart(att: AttachmentItem): void {
	attachments.push(att);
	// Smart mode adaptation
	if (activeMode === "edit" && activeSubMode === "edit" && attachments.filter((a) => a.kind === "image").length >= 2) {
		activeSubMode = "multi_edit";
		showToast("Switched to Multi-Edit (multiple images)");
	} else if (activeMode === "video" && activeSubMode === "t2v" && att.kind === "image") {
		activeSubMode = "i2v";
		showToast("Switched to Image→Video");
	} else if (activeMode === "video" && activeSubMode === "t2v" && att.kind === "video") {
		activeSubMode = "v2v";
		showToast("Switched to Video→Video");
	}
	syncDockUI();
}

function scheduleQuote(): void {
	if (quoteTimer !== null) window.clearTimeout(quoteTimer);
	const needsQuote = (activeMode === "video") || (activeMode === "audio" && activeSubMode === "music");
	if (!needsQuote || !apiKeyStatus.configured) {
		quoteBadge.classList.add("hidden");
		return;
	}
	const mk = modeKeyFor(activeMode, activeSubMode);
	const model = activeModelId(mk);
	if (!model) {
		quoteBadge.classList.add("hidden");
		return;
	}
	quoteBadge.textContent = "est. ...";
	quoteBadge.classList.remove("hidden");
	quoteTimer = window.setTimeout(async () => {
		try {
			const res = await fetchQuote({
				mode: activeMode,
				subMode: activeSubMode,
				model,
				prompt: promptInput.value,
				params: currentParams()
			});
			if (res.ok && typeof res.quote === "number" && Number.isFinite(res.quote)) {
				quoteBadge.textContent = `est. $${res.quote.toFixed(2)}`;
				quoteBadge.classList.toggle("over-cap", prefs.maxUsdCap !== undefined && res.quote > prefs.maxUsdCap);
			} else {
				quoteBadge.classList.add("hidden");
			}
		} catch {
			quoteBadge.classList.add("hidden");
		}
	}, 450);
}

// ── Cells Rendering ─────────────────────────────────────────────────────────

function renderActions() {
	return {
		onInsertRef: (text: string) => {
			insertAtCursor(text);
		},
		onContinueChat: (cell: CellRecord) => {
			activeMode = "chat";
			activeSubMode = "chat";
			parentCellId = cell.id;
			syncDockUI();
			promptInput.focus();
		},
		onRerun: (cell: CellRecord) => {
			void runExplicit(cell.mode as ModeId, cell.subMode, cell.model, cell.prompt, cell.params ?? {}, []);
		},
		onSwitchModel: (modeKey: string, modelId: string) => {
			prefs.models[modeKey] = modelId;
			void updatePrefs({ models: { [modeKey]: modelId } });
			if (modeKey === "chat") switchMode("chat", "chat");
			else if (modeKey === "image") switchMode("image", "generate");
			else if (modeKey === "image_edit") switchMode("edit", "edit");
			else if (modeKey === "image_upscale") switchMode("edit", "upscale");
			else if (modeKey.startsWith("video_")) switchMode("video", modeKey.slice(6));
			else if (modeKey.startsWith("audio_")) switchMode("audio", modeKey.slice(6));
			else if (modeKey === "embedding") switchMode("tools", "embed");
			showToast(`Selected ${modelId}`);
		},
		onRetryPrompt: (prompt: string) => {
			promptInput.value = prompt;
			autoResize();
			promptInput.focus();
		},
		onUseMedia: (
			targetMode: "edit" | "video" | "audio" | "chat" | "tools",
			targetSubMode: string,
			media: { kind: "image" | "video" | "audio" | "file"; mediaId: string; mediaUrl: string; filePath: string; name: string; cellId: number; itemIndex?: number },
			instantRun = false
		) => {
			const att: AttachmentItem = {
				id: `${media.cellId}-${media.itemIndex ?? 0}-${Date.now()}`,
				kind: media.kind,
				name: `@${media.cellId} ${media.name}`,
				role: "primary",
				mediaId: media.mediaId,
				mediaUrl: media.mediaUrl,
				filePath: media.filePath,
				cellId: media.cellId,
				itemIndex: media.itemIndex
			};
			if (instantRun) {
				const mk = modeKeyFor(targetMode, targetSubMode);
				void runExplicit(targetMode, targetSubMode, activeModelId(mk), "", (prefs.defaults?.[paramsKeyFor(targetMode, targetSubMode)] ?? {}), [att]);
				return;
			}
			attachments = [att];
			switchMode(targetMode, targetSubMode);
			promptInput.focus();
		},
		onReadAloud: (text: string) => {
			const mk = "audio_tts";
			const model = activeModelId(mk);
			const pk = "audio_tts";
			const p = { ...(prefs.defaults?.[pk] ?? {}), voice: prefs.ttsVoices?.[model] ?? "af_sky" };
			void runExplicit("audio", "tts", model, text, p, []);
		},
		onUseCharacter: (slug: string, name: string) => {
			prefs.defaults.chat = { ...(prefs.defaults.chat ?? {}), characterSlug: slug };
			void updatePrefs({ defaults: { chat: { characterSlug: slug } } });
			closeModal("chars-modal");
			switchMode("chat", "chat");
			showToast(`Character → ${name} (${slug})`);
			promptInput.focus();
		},
		onOpenLightbox: openLightbox,
		onOpenFile: (mediaId: string, reveal: boolean) => void requestOpenFile({ mediaId, reveal }),
		onResumeJob: (cellId: number) => void requestResumeJob(cellId),
		onPopout: (cellId: number) => {
			void requestPopoutCell(cellId).then((res) => {
				if (res.ok && res.mode === "browser" && res.url) window.open(res.url, "_blank");
			});
		},
		onToast: showToast
	};
}

function updateCellCount(): void {
	const n = cellNodes.size;
	cellCountEl.textContent = `${n} cell${n === 1 ? "" : "s"}`;
	emptyStateEl.classList.toggle("hidden", n > 0);
}

function upsertCellCard(cell: CellRecord): void {
	cellRecords.set(cell.id, cell);
	let card = cellNodes.get(cell.id);
	const isNew = !card;
	if (!card) {
		card = document.createElement("section");
		card.className = "cell";
		card.dataset.cellId = String(cell.id);
		cellNodes.set(cell.id, card);
		cellsEl.appendChild(card);
		updateCellCount();
	}
	card.textContent = "";

	const header = document.createElement("div");
	header.className = "cell-header";

	const left = document.createElement("div");
	left.className = "cell-header-left";
	const refBtn = document.createElement("button");
	refBtn.type = "button";
	refBtn.className = "cell-ref-btn";
	refBtn.textContent = `@${cell.id}`;
	refBtn.title = `Insert @${cell.id} into prompt`;
	refBtn.addEventListener("click", () => insertAtCursor(`@${cell.id} `));

	const modeBadge = document.createElement("span");
	modeBadge.className = `mode-badge mode-${cell.mode}`;
	modeBadge.textContent = cell.subMode && cell.subMode !== cell.mode ? `${cell.mode}/${cell.subMode}` : cell.mode;

	const promptEl = document.createElement("div");
	promptEl.className = "cell-command";
	promptEl.textContent = cell.prompt || `(no prompt)`;
	promptEl.title = "Click to copy into prompt";
	promptEl.addEventListener("click", () => {
		promptInput.value = cell.prompt;
		autoResize();
		promptInput.focus();
	});
	left.append(refBtn, modeBadge, promptEl);

	const right = document.createElement("div");
	right.className = "cell-header-right";
	if (cell.model) {
		const mBadge = document.createElement("span");
		mBadge.className = "type-badge";
		mBadge.textContent = cell.model;
		right.appendChild(mBadge);
	}
	if (cell.status === "running") {
		const stopBtn = document.createElement("button");
		stopBtn.type = "button";
		stopBtn.className = "btn-danger-sm";
		stopBtn.textContent = "Stop";
		stopBtn.addEventListener("click", () => void requestCancel(cell.id));
		right.appendChild(stopBtn);
	} else {
		const dur = document.createElement("span");
		dur.className = "cell-duration";
		dur.textContent = cell.durationMs >= 1000 ? `${(cell.durationMs / 1000).toFixed(1)}s` : `${cell.durationMs}ms`;
		right.appendChild(dur);

		const rerun = iconBtn("\u21BB", "Re-run cell", () => renderActions().onRerun(cell));
		const pop = iconBtn("\u2197", "Pop out window", () => renderActions().onPopout(cell.id));
		const col = iconBtn("\u25BE", "Collapse / expand", () => {
			const c = card!.classList.toggle("collapsed");
			col.textContent = c ? "\u25B8" : "\u25BE";
		});
		const del = iconBtn("\u00D7", "Delete cell", () => {
			void requestDeleteCell(cell.id);
			card!.remove();
			cellNodes.delete(cell.id);
			cellRecords.delete(cell.id);
			updateCellCount();
		}, true);
		right.append(rerun, pop, col, del);
	}

	header.append(left, right);
	const body = document.createElement("div");
	body.className = "cell-body";
	body.appendChild(renderCellBody(cell, renderActions()));
	card.append(header, body);

	if (isNew || cell.status !== "running") {
		notebookEl.scrollTop = notebookEl.scrollHeight;
	}
}

function handleStreamDelta(cellId: number, contentDelta: string, reasoningDelta: string): void {
	let buf = streamBuffers.get(cellId);
	if (!buf) {
		buf = { content: "", reasoning: "", timer: null };
		streamBuffers.set(cellId, buf);
	}
	if (contentDelta) buf.content += contentDelta;
	if (reasoningDelta) buf.reasoning += reasoningDelta;

	if (buf.timer !== null) return;
	buf.timer = window.setTimeout(() => {
		buf!.timer = null;
		const card = cellNodes.get(cellId);
		if (!card) return;
		const answerEl = card.querySelector(".chat-answer");
		if (answerEl) {
			answerEl.textContent = "";
			answerEl.appendChild(renderMarkdown(buf!.content));
		}
		if (buf!.reasoning) {
			const det = card.querySelector(".thinking-block");
			const pre = card.querySelector(".thinking-body");
			if (det && pre) {
				det.classList.remove("hidden");
				pre.textContent = buf!.reasoning;
			}
		}
		const nearBottom = notebookEl.scrollHeight - notebookEl.scrollTop - notebookEl.clientHeight < 140;
		if (nearBottom) notebookEl.scrollTop = notebookEl.scrollHeight;
	}, 45);
}

function iconBtn(label: string, title: string, onClick: () => void, danger = false): HTMLButtonElement {
	const b = document.createElement("button");
	b.type = "button";
	b.className = "cell-action-btn" + (danger ? " danger" : "");
	b.textContent = label;
	b.title = title;
	b.addEventListener("click", onClick);
	return b;
}

// ── Submit & Slash Commands ─────────────────────────────────────────────────

async function runExplicit(
	mode: ModeId,
	subMode: string,
	model: string,
	prompt: string,
	params: Record<string, unknown>,
	atts: AttachmentItem[]
): Promise<void> {
	const res = await requestRun({
		mode,
		subMode,
		model,
		prompt,
		params,
		attachments: atts.map((a) => ({
			kind: a.kind,
			role: a.role,
			mediaId: a.mediaId,
			cellId: a.cellId,
			itemIndex: a.itemIndex,
			filePath: a.filePath,
			name: a.name,
			url: a.url
		})),
		parentCellId: mode === "chat" ? parentCellId : null
	});
	if (!res.ok) showToast(res.error ?? "Request failed");
}

async function submitPrompt(): Promise<void> {
	const text = promptInput.value.trim();
	const mk = modeKeyFor(activeMode, activeSubMode);
	const allowEmpty =
		(activeMode === "edit" && (activeSubMode === "bg_remove" || activeSubMode === "upscale")) ||
		(activeMode === "audio" && activeSubMode === "stt") ||
		(activeMode === "video" && activeSubMode === "upscale") ||
		(activeMode === "tools" && ["balance", "usage", "characters", "models", "traits", "compat", "crypto"].includes(activeSubMode));

	if (!text && !allowEmpty && attachments.length === 0) return;

	if (text && history[history.length - 1] !== text) history.push(text);
	historyIdx = -1;
	draftBeforeHistory = "";
	promptInput.value = "";
	autoResize();
	hideSlashPopup();

	const usedAtts = [...attachments];
	if (activeMode !== "chat" || usedAtts.length > 0) {
		attachments = [];
	}
	const res = await requestRun({
		mode: activeMode,
		subMode: activeSubMode,
		model: activeModelId(mk),
		prompt: text,
		params: currentParams(),
		attachments: usedAtts.map((a) => ({
			kind: a.kind,
			role: a.role,
			mediaId: a.mediaId,
			cellId: a.cellId,
			itemIndex: a.itemIndex,
			filePath: a.filePath,
			name: a.name,
			url: a.url
		})),
		parentCellId: activeMode === "chat" ? parentCellId : null
	});
	if (!res.ok) {
		showToast(res.error ?? "Error");
		promptInput.value = text;
		attachments = usedAtts;
		autoResize();
	}
	syncDockUI();
}

function autoResize(): void {
	promptInput.style.height = "auto";
	promptInput.style.height = `${Math.min(promptInput.scrollHeight, 190)}px`;
}

function insertAtCursor(text: string): void {
	const s = promptInput.selectionStart ?? promptInput.value.length;
	const e = promptInput.selectionEnd ?? s;
	promptInput.value = promptInput.value.slice(0, s) + text + promptInput.value.slice(e);
	promptInput.setSelectionRange(s + text.length, s + text.length);
	autoResize();
	promptInput.focus();
}

// Slash command popup
function updateSlashPopup(): void {
	const val = promptInput.value;
	if (!val.startsWith("/") || val.includes(" ") || val.includes("\n")) {
		hideSlashPopup();
		return;
	}
	const q = val.toLowerCase();
	slashItems = SLASH_COMMANDS.filter(([cmd]) => cmd.startsWith(q));
	if (slashItems.length === 0) {
		hideSlashPopup();
		return;
	}
	if (slashSelectedIdx >= slashItems.length) slashSelectedIdx = 0;
	slashPopup.textContent = "";
	slashItems.forEach(([cmd, desc], idx) => {
		const row = document.createElement("button");
		row.type = "button";
		row.className = "slash-item" + (idx === slashSelectedIdx ? " active" : "");
		const cEl = document.createElement("span");
		cEl.className = "mono-xs accent-txt";
		cEl.textContent = cmd;
		const dEl = document.createElement("span");
		dEl.className = "muted";
		dEl.textContent = desc;
		row.append(cEl, dEl);
		row.addEventListener("mousedown", (e) => {
			e.preventDefault();
			acceptSlash(cmd);
		});
		slashPopup.appendChild(row);
	});
	slashPopup.classList.remove("hidden");
}

function acceptSlash(cmd: string): void {
	promptInput.value = cmd + " ";
	hideSlashPopup();
	promptInput.focus();
	autoResize();
}

function hideSlashPopup(): void {
	slashItems = [];
	slashPopup.classList.add("hidden");
}

// ── File Upload & Drag-and-Drop ─────────────────────────────────────────────

async function stageFile(file: File): Promise<AttachmentItem | null> {
	return new Promise((resolve) => {
		const reader = new FileReader();
		reader.onload = async () => {
			const b64 = String(reader.result ?? "");
			const res = await uploadBase64File({ name: file.name, dataBase64: b64 });
			if (!res.ok || !res.mediaId || !res.mediaUrl || !res.filePath) {
				showToast(res.error ?? "Upload failed");
				resolve(null);
				return;
			}
			resolve({
				id: `up-${res.mediaId}`,
				kind: res.kind ?? "file",
				name: res.name ?? file.name,
				role: "primary",
				mediaId: res.mediaId,
				mediaUrl: res.mediaUrl,
				filePath: res.filePath
			});
		};
		reader.onerror = () => resolve(null);
		reader.readAsDataURL(file);
	});
}

attachBtn.addEventListener("click", () => {
	cloneVoiceModeModel = null;
	attachFileInput.click();
});

attachFileInput.addEventListener("change", async () => {
	const files = Array.from(attachFileInput.files ?? []);
	attachFileInput.value = "";
	if (cloneVoiceModeModel && files[0]) {
		const model = cloneVoiceModeModel;
		cloneVoiceModeModel = null;
		const staged = await stageFile(files[0]);
		if (staged?.mediaId) {
			showToast("Cloning voice...");
			const res = await requestCloneVoice({ model, mediaId: staged.mediaId, label: files[0].name.replace(/\.[^.]+$/, "") });
			if (res.ok && res.voiceId && res.prefs) {
				prefs = res.prefs;
				syncDockUI();
				showToast(`Cloned voice ready: ${res.voiceId}`);
			} else {
				showToast(res.error ?? "Voice clone failed");
			}
		}
		return;
	}
	for (const f of files) {
		const att = await stageFile(f);
		if (att) addAttachmentSmart(att);
	}
});

appEl.addEventListener("dragover", (e) => {
	e.preventDefault();
	appEl.classList.add("drop-active");
});
appEl.addEventListener("dragleave", (e) => {
	if (e.target === appEl || !appEl.contains(e.relatedTarget as Node | null)) appEl.classList.remove("drop-active");
});
appEl.addEventListener("drop", async (e) => {
	e.preventDefault();
	appEl.classList.remove("drop-active");
	const files = Array.from(e.dataTransfer?.files ?? []);
	for (const f of files) {
		const att = await stageFile(f);
		if (att) addAttachmentSmart(att);
	}
});

// ── Modals & Lightbox ───────────────────────────────────────────────────────

function openModal(id: string): void {
	document.getElementById(id)?.classList.remove("hidden");
}
function closeModal(id: string): void {
	document.getElementById(id)?.classList.add("hidden");
}
document.querySelectorAll("[data-close]").forEach((el) => {
	el.addEventListener("click", () => closeModal((el as HTMLElement).dataset.close!));
});

function openLightbox(url: string, caption: string, kind: "image" | "video"): void {
	if (kind === "video") {
		lightboxImg.classList.add("hidden");
		lightboxVideo.classList.remove("hidden");
		lightboxVideo.src = url;
	} else {
		lightboxVideo.pause();
		lightboxVideo.classList.add("hidden");
		lightboxImg.classList.remove("hidden");
		lightboxImg.src = url;
	}
	lightboxCaption.textContent = caption;
	lightboxEl.classList.remove("hidden");
}
function closeLightbox(): void {
	lightboxEl.classList.add("hidden");
	lightboxImg.src = "";
	lightboxVideo.pause();
	lightboxVideo.removeAttribute("src");
	lightboxVideo.load();
}
lightboxBackdrop.addEventListener("click", closeLightbox);

// Settings modal
const settingsKeyStatus = document.getElementById("settings-key-status")!;
const settingsApiKey = document.getElementById("settings-api-key") as HTMLInputElement;
const settingsOutputsDir = document.getElementById("settings-outputs-dir") as HTMLInputElement;
const settingsMaxUsd = document.getElementById("settings-max-usd") as HTMLInputElement;
const settingsAutoCleanup = document.getElementById("settings-auto-cleanup") as HTMLInputElement;
const settingsPrivacyOnly = document.getElementById("settings-privacy-only") as HTMLInputElement;

function updateKeyStatusUi(): void {
	settingsKeyStatus.textContent = apiKeyStatus.configured
		? `\u2713 Configured (source: ${apiKeyStatus.source})`
		: "\u26A0 No API key found. Enter one below or set VENICE_API_KEY.";
	settingsKeyStatus.className = "key-status-box " + (apiKeyStatus.configured ? "ok" : "warn");
}

settingsBtn.addEventListener("click", () => {
	updateKeyStatusUi();
	settingsApiKey.value = "";
	settingsOutputsDir.value = outputsDir;
	settingsMaxUsd.value = prefs.maxUsdCap !== undefined ? String(prefs.maxUsdCap) : "";
	settingsAutoCleanup.checked = prefs.autoCleanupRemote !== false;
	settingsPrivacyOnly.checked = Boolean(prefs.privacyOnly);
	openModal("settings-modal");
});

document.getElementById("settings-save-btn")!.addEventListener("click", async () => {
	const patch: Record<string, unknown> = {
		outputsDir: settingsOutputsDir.value.trim(),
		maxUsdCap: settingsMaxUsd.value.trim() ? Number(settingsMaxUsd.value.trim()) : null,
		autoCleanupRemote: settingsAutoCleanup.checked,
		privacyOnly: settingsPrivacyOnly.checked
	};
	if (settingsApiKey.value.trim()) patch.apiKey = settingsApiKey.value.trim();
	const res = await saveSettings(patch);
	if (res.ok) {
		if (res.apiKey) apiKeyStatus = res.apiKey;
		if (res.outputsDir) {
			outputsDir = res.outputsDir;
			outputsHint.textContent = outputsDir;
		}
		if (res.prefs) prefs = res.prefs;
		updateKeyStatusUi();
		closeModal("settings-modal");
		syncDockUI();
		showToast("Settings saved");
	} else {
		showToast(res.error ?? "Save failed");
	}
});

document.getElementById("settings-refresh-catalog-btn")!.addEventListener("click", async () => {
	showToast("Refreshing live catalog...");
	const res = await refreshModels();
	if (res.ok && res.catalog) {
		catalog = res.catalog;
		updateCatalogPill();
		syncDockUI();
		showToast(`Loaded ${catalog.total} models`);
	} else {
		showToast(res.error ?? "Catalog refresh failed");
	}
});

// Characters modal
const charsSearchInput = document.getElementById("chars-search-input") as HTMLInputElement;
const charsSortSelect = document.getElementById("chars-sort-select") as HTMLSelectElement;
const charsGrid = document.getElementById("chars-grid")!;

async function loadCharactersModal(): Promise<void> {
	charsGrid.textContent = "Loading characters...";
	const res = await fetchCharacters(charsSearchInput.value, charsSortSelect.value);
	charsGrid.textContent = "";
	if (!res.ok) {
		charsGrid.textContent = res.error ?? "Failed to load characters";
		return;
	}
	for (const ch of res.characters ?? []) {
		charsGrid.appendChild(buildCharacterCard(ch, renderActions().onUseCharacter));
	}
	if ((res.characters ?? []).length === 0) charsGrid.textContent = "No matching characters.";
}

charsBtn.addEventListener("click", () => {
	openModal("chars-modal");
	void loadCharactersModal();
});
document.getElementById("chars-search-btn")!.addEventListener("click", () => void loadCharactersModal());
charsSearchInput.addEventListener("keydown", (e) => {
	if (e.key === "Enter") void loadCharactersModal();
});

// Topbar quick actions
function updateCatalogPill(): void {
	catalogPill.textContent = `${catalog.total} models (${catalog.source})`;
}

catalogPill.addEventListener("click", async () => {
	catalogPill.textContent = "refreshing...";
	const res = await refreshModels();
	if (res.ok && res.catalog) {
		catalog = res.catalog;
		updateCatalogPill();
		syncDockUI();
		showToast(`Catalog refreshed (${catalog.total})`);
	} else {
		updateCatalogPill();
		showToast(res.error ?? "Refresh failed");
	}
});

async function refreshBalancePill(): Promise<void> {
	if (!apiKeyStatus.configured) {
		balancePill.textContent = "No API key";
		return;
	}
	try {
		const res = await fetchBalance();
		if (res.ok && res.balance?.balances) {
			const parts: string[] = [];
			if (res.balance.balances.usd != null) parts.push(`$${Number(res.balance.balances.usd).toFixed(2)}`);
			if (res.balance.balances.diem != null) parts.push(`${Number(res.balance.balances.diem).toFixed(2)} DIEM`);
			balancePill.textContent = parts.join(" · ") || "Balance";
		}
	} catch {
		// Leave label
	}
}

balancePill.addEventListener("click", () => {
	void refreshBalancePill();
	void runExplicit("tools", "balance", "", "/balance", {}, []);
});

jobsBtn.addEventListener("click", () => {
	const running = Array.from(cellRecords.values()).filter((c) => c.status === "running");
	showToast(running.length === 0 ? "No active jobs" : `${running.length} active job(s): ${running.map((c) => `@${c.id}`).join(", ")}`);
});

clearBtn.addEventListener("click", async () => {
	await requestClear();
	cellsEl.textContent = "";
	cellNodes.clear();
	cellRecords.clear();
	parentCellId = null;
	updateCellCount();
	syncDockUI();
});

paramsToggleBtn.addEventListener("click", () => {
	paramsOpen = !paramsOpen;
	syncDockUI();
});

modeTabsEl.querySelectorAll(".mode-tab").forEach((btn) => {
	btn.addEventListener("click", () => switchMode((btn as HTMLElement).dataset.mode as ModeId));
});

runBtn.addEventListener("click", () => void submitPrompt());

// Prompt input keyboard shortcuts
promptInput.addEventListener("input", () => {
	autoResize();
	updateSlashPopup();
	scheduleQuote();
});

promptInput.addEventListener("keydown", async (e) => {
	if (!slashPopup.classList.contains("hidden") && slashItems.length > 0) {
		if (e.key === "ArrowDown") { e.preventDefault(); slashSelectedIdx = (slashSelectedIdx + 1) % slashItems.length; updateSlashPopup(); return; }
		if (e.key === "ArrowUp") { e.preventDefault(); slashSelectedIdx = (slashSelectedIdx - 1 + slashItems.length) % slashItems.length; updateSlashPopup(); return; }
		if (e.key === "Tab" || (e.key === "Enter" && !e.shiftKey)) { e.preventDefault(); acceptSlash(slashItems[slashSelectedIdx][0]); return; }
		if (e.key === "Escape") { e.preventDefault(); hideSlashPopup(); return; }
	}
	if (e.key === "Enter" && !e.shiftKey && !e.altKey) {
		e.preventDefault();
		await submitPrompt();
		return;
	}
	const cursor = promptInput.selectionStart ?? 0;
	if (e.key === "ArrowUp" && !promptInput.value.slice(0, cursor).includes("\n") && history.length > 0) {
		e.preventDefault();
		if (historyIdx === -1) { draftBeforeHistory = promptInput.value; historyIdx = history.length - 1; }
		else if (historyIdx > 0) historyIdx--;
		promptInput.value = history[historyIdx];
		autoResize();
	} else if (e.key === "ArrowDown" && !promptInput.value.slice(cursor).includes("\n") && historyIdx >= 0) {
		e.preventDefault();
		if (historyIdx < history.length - 1) promptInput.value = history[++historyIdx];
		else { historyIdx = -1; promptInput.value = draftBeforeHistory; }
		autoResize();
	}
});

// History search overlay (Ctrl+R)
function renderHistorySearch(): void {
	const needle = historySearchInput.value.trim().toLowerCase();
	const seen = new Set<string>();
	historyResults.textContent = "";
	for (let i = history.length - 1; i >= 0; i--) {
		const cmd = history[i];
		if (seen.has(cmd) || (needle && !cmd.toLowerCase().includes(needle))) continue;
		seen.add(cmd);
		const b = document.createElement("button");
		b.type = "button";
		b.className = "history-item";
		b.textContent = cmd;
		b.addEventListener("click", () => {
			promptInput.value = cmd;
			historyPopup.classList.add("hidden");
			autoResize();
			promptInput.focus();
		});
		historyResults.appendChild(b);
		if (seen.size >= 40) break;
	}
}
historySearchInput.addEventListener("input", renderHistorySearch);
historySearchInput.addEventListener("keydown", (e) => {
	if (e.key === "Escape") { historyPopup.classList.add("hidden"); promptInput.focus(); }
	else if (e.key === "Enter") {
		const first = historyResults.querySelector(".history-item") as HTMLButtonElement | null;
		first?.click();
	}
});

document.addEventListener("keydown", (e) => {
	if (e.key === "Escape") {
		if (!lightboxEl.classList.contains("hidden")) closeLightbox();
		else if (!historyPopup.classList.contains("hidden")) historyPopup.classList.add("hidden");
		else if (modelPicker.isOpen()) modelPicker.close();
		else { closeModal("settings-modal"); closeModal("chars-modal"); }
	}
	if (e.ctrlKey && !e.shiftKey && !e.altKey) {
		const k = e.key.toLowerCase();
		if (k === "r") {
			e.preventDefault();
			historyPopup.classList.remove("hidden");
			historySearchInput.value = "";
			renderHistorySearch();
			historySearchInput.focus();
		} else if (k === "m") {
			e.preventDefault();
			modelPicker.toggle();
		}
	}
});

// Example chips
for (const ex of EXAMPLES) {
	const chip = document.createElement("button");
	chip.type = "button";
	chip.className = "example-chip";
	chip.textContent = ex;
	chip.addEventListener("click", () => {
		promptInput.value = ex;
		autoResize();
		promptInput.focus();
	});
	exampleChipsEl.appendChild(chip);
}

// WebSocket events
const socket = new SandoloSocket(
	(msg) => {
		const ev = String(msg.event ?? "");
		if (ev === "cell_started" || ev === "cell_completed" || ev === "cell_error") {
			const cell = msg.cell as CellRecord;
			const buf = streamBuffers.get(cell.id);
			if (ev !== "cell_started" && buf) {
				if (buf.timer !== null) window.clearTimeout(buf.timer);
				streamBuffers.delete(cell.id);
			}
			upsertCellCard(cell);
		} else if (ev === "cell_delta") {
			handleStreamDelta(
				Number(msg.cellId),
				String(msg.contentDelta ?? ""),
				String(msg.reasoningDelta ?? "")
			);
		} else if (ev === "cell_progress") {
			const card = cellNodes.get(Number(msg.cellId));
			const body = card?.querySelector(".cell-body");
			if (body) {
				body.textContent = "";
				body.appendChild(renderRunningProgress(String(msg.message ?? "Working..."), Number(msg.percent ?? 20)));
			}
		} else if (ev === "jobs_changed") {
			const n = Number(msg.runningJobs ?? 0);
			jobsBtn.textContent = `Jobs (${n})`;
			jobsBtn.classList.toggle("jobs-btn-active", n > 0);
		} else if (ev === "catalog_updated") {
			catalog = msg.catalog as CatalogPayload;
			updateCatalogPill();
			syncDockUI();
		} else if (ev === "notebook_cleared") {
			cellsEl.textContent = "";
			cellNodes.clear();
			cellRecords.clear();
			updateCellCount();
		} else if (ev === "prompt_insert") {
			insertAtCursor(String(msg.text ?? ""));
		}
	},
	(status) => {
		wsStatusEl.textContent = status;
		wsStatusEl.className = `status-pill status-${status}`;
	}
);

async function bootstrap(): Promise<void> {
	try {
		const init = await fetchInit();
		apiKeyStatus = init.apiKey;
		outputsDir = init.outputsDir;
		outputsHint.textContent = outputsDir;
		prefs = init.prefs;
		catalog = init.catalog;
		history = init.history ?? [];
		activeMode = (prefs.activeMode ?? "chat") as ModeId;
		const subs = SUBMODES[activeMode] ?? SUBMODES.chat;
		activeSubMode = prefs.activeSubModes?.[activeMode] && subs.some(([id]) => id === prefs.activeSubModes[activeMode])
			? prefs.activeSubModes[activeMode]
			: subs[0][0];
		jobsBtn.textContent = `Jobs (${init.runningJobs ?? 0})`;
		jobsBtn.classList.toggle("jobs-btn-active", (init.runningJobs ?? 0) > 0);
		updateCatalogPill();
		for (const cell of init.cells ?? []) upsertCellCard(cell);
		syncDockUI();
		void refreshBalancePill();
	} catch {
		showToast("Failed to connect to Sandolo backend");
	}
	socket.connect();
	promptInput.focus();
}

void bootstrap();
