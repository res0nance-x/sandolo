import { CatalogPayload, ModeId, PrefsState, VeniceModel } from "./types.js";

export interface ParamsContext {
	mode: ModeId;
	subMode: string;
	model: VeniceModel | undefined;
	catalog: CatalogPayload;
	prefs: PrefsState;
	onChange: (modeKey: string, patch: Record<string, unknown>, triggerQuote?: boolean) => void;
	onCloneVoice: (modelId: string) => void;
}

export function renderParamsDrawer(container: HTMLElement, ctx: ParamsContext): void {
	container.textContent = "";
	const { mode, subMode, model, catalog, prefs, onChange } = ctx;
	const stateKey = paramsKeyFor(mode, subMode);
	const cur = (prefs.defaults?.[stateKey] ?? {}) as Record<string, unknown>;

	const grid = document.createElement("div");
	grid.className = "params-grid";

	const setVal = (key: string, val: unknown, quote = false) => {
		onChange(stateKey, { [key]: val }, quote);
	};

	if (mode === "chat") {
		grid.append(
			selectField("Web Search", String(cur.webSearch ?? "off"), [
				["off", "Off"],
				["auto", "Auto"],
				["on", "On"]
			], (v) => setVal("webSearch", v)),
			toggleField("X Search (Grok)", Boolean(cur.xSearch), (v) => setVal("xSearch", v)),
			toggleField("Citations", cur.webCitations !== false, (v) => setVal("webCitations", v)),
			toggleField("Web Scrape URLs", Boolean(cur.webScraping), (v) => setVal("webScraping", v)),
			toggleField("Stream", cur.stream !== false, (v) => setVal("stream", v)),
			toggleField("Disable Thinking", Boolean(cur.disableThinking), (v) => setVal("disableThinking", v)),
			toggleField("Strip Thinking", Boolean(cur.stripThinking), (v) => setVal("stripThinking", v)),
			toggleField("Venice Sys Prompt", cur.includeVeniceSystemPrompt !== false, (v) => setVal("includeVeniceSystemPrompt", v)),
			toggleField("JSON Mode", Boolean(cur.jsonMode), (v) => setVal("jsonMode", v)),
			selectField("Reasoning Effort", String(cur.reasoningEffort ?? "auto"), [
				["auto", "Default"],
				["none", "none"],
				["minimal", "minimal"],
				["low", "low"],
				["medium", "medium"],
				["high", "high"],
				["xhigh", "xhigh"],
				["max", "max"]
			], (v) => setVal("reasoningEffort", v)),
			numberField("Temperature", cur.temperature, 0, 2, 0.05, "default", (v) => setVal("temperature", v)),
			numberField("Top-P", cur.topP, 0, 1, 0.05, "default", (v) => setVal("topP", v)),
			numberField("Max Tokens", cur.maxTokens, 1, 131072, 128, "default", (v) => setVal("maxTokens", v)),
			textField("Character Slug", String(cur.characterSlug ?? ""), "e.g. alan-watts", (v) => setVal("characterSlug", v)),
			textField("Prompt Cache Key", String(cur.promptCacheKey ?? ""), "optional", (v) => setVal("promptCacheKey", v)),
			selectField("Cache Retention", String(cur.promptCacheRetention ?? "auto"), [
				["auto", "Default"],
				["default", "default"],
				["extended", "extended"],
				["24h", "24h"]
			], (v) => setVal("promptCacheRetention", v))
		);
		const sysRow = document.createElement("div");
		sysRow.className = "params-wide";
		sysRow.appendChild(textareaField("System Prompt", String(cur.systemPrompt ?? ""), "Optional system instructions...", (v) => setVal("systemPrompt", v)));
		container.append(grid, sysRow);
		return;
	}

	if (mode === "image") {
		const sizing = String(cur.sizingMode ?? "ratio");
		const styleOpts: Array<[string, string]> = [["", "None"], ...catalog.styles.map((s): [string, string] => [s, s])];
		grid.append(
			selectField("Sizing", sizing, [["ratio", "Aspect Ratio + Tier"], ["pixels", "Pixels (W×H)"]], (v) => {
				setVal("sizingMode", v);
				renderParamsDrawer(container, {
					...ctx,
					prefs: {
						...prefs,
						defaults: { ...prefs.defaults, [stateKey]: { ...cur, sizingMode: v } }
					}
				});
			})
		);
		if (sizing === "pixels") {
			grid.append(
				numberField("Width", cur.width ?? 1024, 64, 1280, 64, "1024", (v) => setVal("width", v)),
				numberField("Height", cur.height ?? 1024, 64, 1280, 64, "1024", (v) => setVal("height", v))
			);
		} else {
			grid.append(
				selectField("Aspect Ratio", String(cur.aspectRatio ?? "1:1"), [
					["1:1", "1:1"], ["16:9", "16:9"], ["9:16", "9:16"], ["4:3", "4:3"], ["3:4", "3:4"],
					["3:2", "3:2"], ["2:3", "2:3"], ["21:9", "21:9"], ["9:21", "9:21"]
				], (v) => setVal("aspectRatio", v)),
				selectField("Resolution Tier", String(cur.resolution ?? "default"), [
					["default", "Model default"], ["1K", "1K"], ["1.5K", "1.5K"], ["2K", "2K"], ["4K", "4K"]
				], (v) => setVal("resolution", v))
			);
		}
		grid.append(
			selectField("Quality", String(cur.quality ?? "default"), [
				["default", "Default"], ["low", "low"], ["medium", "medium"], ["high", "high"]
			], (v) => setVal("quality", v)),
			selectField("Format", String(cur.format ?? "png"), [["png", "PNG"], ["webp", "WebP"], ["jpeg", "JPEG"]], (v) => setVal("format", v)),
			selectField("Variants", String(cur.variants ?? 1), [["1", "1"], ["2", "2"], ["3", "3"], ["4", "4"]], (v) => setVal("variants", Number(v))),
			selectField("Style Preset", String(cur.stylePreset ?? ""), styleOpts, (v) => setVal("stylePreset", v)),
			textField("Seed", cur.seed !== undefined && cur.seed !== null ? String(cur.seed) : "", "random", (v) => setVal("seed", v === "" ? null : Number(v))),
			numberField("Steps", cur.steps, 1, 100, 1, "default", (v) => setVal("steps", v)),
			numberField("CFG Scale", cur.cfgScale, 0.5, 20, 0.5, "default", (v) => setVal("cfgScale", v)),
			numberField("LoRA Strength", cur.loraStrength, 0, 100, 5, "default", (v) => setVal("loraStrength", v)),
			numberField("Style Ref Str.", cur.styleRefStrength, 0.1, 1, 0.05, "default", (v) => setVal("styleRefStrength", v)),
			toggleField("Hide Watermark", cur.hideWatermark !== false, (v) => setVal("hideWatermark", v)),
			toggleField("Safe Mode Blur", Boolean(cur.safeMode), (v) => setVal("safeMode", v)),
			toggleField("Enhance Prompt", Boolean(cur.enhancePrompt), (v) => setVal("enhancePrompt", v)),
			toggleField("Web Search", Boolean(cur.enableWebSearch), (v) => setVal("enableWebSearch", v)),
			toggleField("Embed EXIF", Boolean(cur.embedExifMetadata), (v) => setVal("embedExifMetadata", v))
		);
		const negRow = document.createElement("div");
		negRow.className = "params-wide";
		negRow.appendChild(textField("Negative Prompt", String(cur.negativePrompt ?? ""), "Things to avoid...", (v) => setVal("negativePrompt", v)));
		container.append(grid, negRow);
		return;
	}

	if (mode === "edit") {
		if (subMode === "bg_remove") {
			const note = document.createElement("div");
			note.className = "params-note";
			note.textContent = "Removes the background from the attached image and outputs a transparent PNG cutout.";
			container.appendChild(note);
			return;
		}
		if (subMode === "upscale") {
			grid.append(
				selectField("Scale Factor", String(cur.scale ?? 2), [["2", "2x"], ["4", "4x"]], (v) => setVal("scale", Number(v))),
				numberField("Creativity (0–0.02)", cur.creativity, 0, 0.02, 0.002, "default", (v) => setVal("creativity", v))
			);
			container.appendChild(grid);
			return;
		}
		grid.append(
			selectField("Aspect Ratio", String(cur.aspectRatio ?? "default"), [
				["default", "Auto / Source"], ["auto", "auto"], ["1:1", "1:1"], ["16:9", "16:9"], ["9:16", "9:16"], ["4:3", "4:3"], ["3:4", "3:4"]
			], (v) => setVal("aspectRatio", v)),
			selectField("Resolution", String(cur.resolution ?? "default"), [
				["default", "Default"], ["1K", "1K"], ["1.5K", "1.5K"], ["2K", "2K"], ["4K", "4K"]
			], (v) => setVal("resolution", v)),
			selectField("Format", String(cur.outputFormat ?? "png"), [["png", "PNG"], ["webp", "WebP"], ["jpeg", "JPEG"]], (v) => setVal("outputFormat", v)),
			toggleField("Enhance Prompt", Boolean(cur.enhancePrompt), (v) => setVal("enhancePrompt", v)),
			toggleField("Safe Mode Blur", Boolean(cur.safeMode), (v) => setVal("safeMode", v))
		);
		if (subMode === "multi_edit") {
			grid.append(
				selectField("Quality", String(cur.quality ?? "default"), [
					["default", "Default"], ["low", "low"], ["medium", "medium"], ["high", "high"]
				], (v) => setVal("quality", v))
			);
		}
		container.appendChild(grid);
		return;
	}

	if (mode === "video") {
		if (subMode === "upscale") {
			grid.append(
				selectField("Upscale Factor", String(cur.upscaleFactor ?? 2), [["1", "1x (Restore)"], ["2", "2x"], ["4", "4x"]], (v) => setVal("upscaleFactor", Number(v), true)),
				textField("Or Source Video URL", String(cur.videoUrl ?? ""), "https://...", (v) => setVal("videoUrl", v, true))
			);
			container.appendChild(grid);
			return;
		}
		const c = model?.constraints ?? {};
		const durations = Array.isArray(c.durations) && c.durations.length > 0 ? c.durations : ["5s", "8s", "10s", "15s"];
		const ratios = Array.isArray(c.aspect_ratios) && c.aspect_ratios.length > 0 ? c.aspect_ratios : ["16:9", "9:16", "1:1", "4:3", "3:4"];
		const resolutions = Array.isArray(c.resolutions) && c.resolutions.length > 0 ? c.resolutions : [];

		grid.append(
			selectField("Duration", String(cur.duration ?? durations[0]), durations.map((d): [string, string] => [d, d]), (v) => setVal("duration", v, true)),
			selectField("Aspect Ratio", String(cur.aspectRatio ?? (ratios.includes("16:9") ? "16:9" : ratios[0])), ratios.map((r): [string, string] => [r, r]), (v) => setVal("aspectRatio", v, true))
		);
		if (resolutions.length > 0) {
			grid.append(selectField("Resolution", String(cur.resolution ?? "default"), [["default", "Default"], ...resolutions.map((r): [string, string] => [r, r])], (v) => setVal("resolution", v, true)));
		} else {
			grid.append(selectField("Resolution", String(cur.resolution ?? "default"), [["default", "Default"], ["480p", "480p"], ["720p", "720p"], ["1080p", "1080p"], ["4K", "4K"]], (v) => setVal("resolution", v, true)));
		}
		if (c.audio_configurable === true || c.audio === undefined) {
			grid.append(toggleField("Generate Audio", cur.audio !== false, (v) => setVal("audio", v, true)));
		} else {
			const fixedNote = document.createElement("div");
			fixedNote.className = "params-note";
			fixedNote.textContent = c.audio ? "Audio: always ON" : "Audio: unsupported";
			grid.appendChild(fixedNote);
		}
		if (subMode === "r2v") {
			grid.append(selectField("Task Type", String(cur.taskType ?? "auto"), [
				["auto", "auto"], ["reference", "reference"], ["edit", "edit"], ["extend", "extend"]
			], (v) => setVal("taskType", v)));
		}
		const negRow = document.createElement("div");
		negRow.className = "params-wide";
		negRow.appendChild(textField("Negative Prompt", String(cur.negativePrompt ?? ""), "Motion/artifacts to avoid...", (v) => setVal("negativePrompt", v)));
		container.append(grid, negRow);
		if (subMode === "i2v" && model?.id.includes("multi-angle")) {
			const trajRow = document.createElement("div");
			trajRow.className = "params-wide";
			trajRow.appendChild(textareaField("Camera Trajectory JSON", String(cur.cameraTrajectory ?? ""), '[{"time":0,"azimuth":0,"elevation":0,"distance":1},{"time":1,"azimuth":90,"elevation":10,"distance":1}]', (v) => setVal("cameraTrajectory", v)));
			container.appendChild(trajRow);
		}
		return;
	}

	if (mode === "audio") {
		if (subMode === "tts") {
			const modelId = model?.id ?? "tts-kokoro";
			const presetVoices = model?.voices ?? [];
			const cloned = (prefs.clonedVoices ?? []).filter((cv) => cv.model === modelId);
			const savedVoice = prefs.ttsVoices?.[modelId] ?? model?.defaultVoice ?? presetVoices[0] ?? "af_sky";
			const voiceOpts: Array<[string, string]> = [];
			for (const cv of cloned) voiceOpts.push([cv.id, `\u2728 ${cv.label} (cloned)`]);
			for (const v of presetVoices) voiceOpts.push([v, v === model?.defaultVoice ? `${v} (default)` : v]);
			if (voiceOpts.length === 0) voiceOpts.push([savedVoice, savedVoice]);

			const fmts = model?.supportedFormats?.length ? model.supportedFormats : ["mp3", "wav", "opus", "aac", "flac", "pcm"];
			grid.append(
				selectField("Voice", savedVoice, voiceOpts, (v) => onChange("__ttsVoice__", { [modelId]: v })),
				selectField("Format", String(cur.format ?? fmts[0]), fmts.map((f): [string, string] => [f, f.toUpperCase()]), (v) => setVal("format", v)),
				numberField("Speed (0.25–4)", cur.speed ?? 1.0, 0.25, 4.0, 0.05, "1.0", (v) => setVal("speed", v)),
				numberField("Temperature", cur.temperature, 0, 2, 0.05, "default", (v) => setVal("temperature", v)),
				toggleField("Streaming", Boolean(cur.streaming), (v) => setVal("streaming", v))
			);
			if (model?.supportsCustomVoiceId) {
				grid.append(textField("Custom Voice ID", "", "e.g. vv_... or provider ID", (v) => {
					if (v.trim()) onChange("__ttsVoice__", { [modelId]: v.trim() });
				}));
			}
			container.appendChild(grid);
			if (model?.voiceCloning) {
				const cloneBtn = document.createElement("button");
				cloneBtn.type = "button";
				cloneBtn.className = "btn-chip params-inline-btn";
				cloneBtn.textContent = "\u{1F399} Clone Voice from Audio Sample";
				cloneBtn.addEventListener("click", () => ctx.onCloneVoice(modelId));
				container.appendChild(cloneBtn);
			}
			return;
		}
		if (subMode === "music") {
			grid.append(
				numberField("Duration (sec)", cur.durationSeconds, 1, 300, 5, "default", (v) => setVal("durationSeconds", v, true)),
				numberField("Speed", cur.speed, 0.5, 2.0, 0.1, "default", (v) => setVal("speed", v)),
				textField("Voice", String(cur.voice ?? ""), "optional", (v) => setVal("voice", v)),
				toggleField("Instrumental", Boolean(cur.forceInstrumental), (v) => setVal("forceInstrumental", v)),
				toggleField("Seamless Loop", Boolean(cur.loop), (v) => setVal("loop", v)),
				toggleField("Lyrics Optimizer", Boolean(cur.lyricsOptimizer), (v) => setVal("lyricsOptimizer", v))
			);
			const lyrRow = document.createElement("div");
			lyrRow.className = "params-wide";
			lyrRow.appendChild(textareaField("Lyrics (optional)", String(cur.lyrics ?? ""), "[Verse 1] ...", (v) => setVal("lyrics", v)));
			container.append(grid, lyrRow);
			return;
		}
		// STT
		grid.append(
			textField("Language (ISO)", String(cur.language ?? ""), "auto (e.g. en, es)", (v) => setVal("language", v)),
			toggleField("Timestamps", cur.timestamps !== false, (v) => setVal("timestamps", v)),
			selectField("Response Format", String(cur.responseFormat ?? "json"), [["json", "JSON"], ["text", "Text"]], (v) => setVal("responseFormat", v))
		);
		container.appendChild(grid);
		return;
	}

	if (mode === "tools") {
		if (subMode === "search") {
			grid.append(
				selectField("Provider", String(cur.provider ?? "exa"), [["exa", "Exa"], ["brave", "Brave"], ["google", "Google"]], (v) => setVal("provider", v)),
				numberField("Max Results", cur.limit ?? 8, 1, 30, 1, "8", (v) => setVal("limit", v))
			);
			container.appendChild(grid);
		} else if (subMode === "embed") {
			grid.append(selectField("Encoding", String(cur.encodingFormat ?? "float"), [["float", "Float"], ["base64", "Base64"]], (v) => setVal("encodingFormat", v)));
			container.appendChild(grid);
		} else if (subMode === "responses") {
			grid.append(
				numberField("Max Output Tokens", cur.maxTokens, 1, 131072, 128, "default", (v) => setVal("maxTokens", v)),
				selectField("Reasoning Effort", String(cur.reasoningEffort ?? "auto"), [
					["auto", "Default"], ["none", "none"], ["minimal", "minimal"], ["low", "low"],
					["medium", "medium"], ["high", "high"], ["xhigh", "xhigh"], ["max", "max"]
				], (v) => setVal("reasoningEffort", v))
			);
			container.appendChild(grid);
		} else {
			const note = document.createElement("div");
			note.className = "params-note";
			note.textContent = "No extra parameters needed for this tool.";
			container.appendChild(note);
		}
	}
}

export function paramsKeyFor(mode: ModeId, subMode: string): string {
	if (mode === "video") return `video_${subMode}`;
	if (mode === "audio") return `audio_${subMode}`;
	if (mode === "edit") return `edit_${subMode}`;
	if (mode === "tools") return `tools_${subMode}`;
	return mode;
}

function selectField(
	label: string,
	value: string,
	options: Array<[string, string]>,
	onInput: (val: string) => void
): HTMLElement {
	const wrap = document.createElement("label");
	wrap.className = "pfield";
	const title = document.createElement("span");
	title.textContent = label;
	const sel = document.createElement("select");
	for (const [val, txt] of options) {
		const opt = document.createElement("option");
		opt.value = val;
		opt.textContent = txt;
		if (val === value) opt.selected = true;
		sel.appendChild(opt);
	}
	sel.addEventListener("change", () => onInput(sel.value));
	wrap.append(title, sel);
	return wrap;
}

function numberField(
	label: string,
	value: unknown,
	min: number,
	max: number,
	step: number,
	placeholder: string,
	onInput: (val: number | null) => void
): HTMLElement {
	const wrap = document.createElement("label");
	wrap.className = "pfield";
	const title = document.createElement("span");
	title.textContent = label;
	const inp = document.createElement("input");
	inp.type = "number";
	inp.min = String(min);
	inp.max = String(max);
	inp.step = String(step);
	inp.placeholder = placeholder;
	if (typeof value === "number" && Number.isFinite(value)) inp.value = String(value);
	inp.addEventListener("change", () => {
		const raw = inp.value.trim();
		if (raw === "") onInput(null);
		else {
			const n = Number(raw);
			onInput(Number.isFinite(n) ? n : null);
		}
	});
	wrap.append(title, inp);
	return wrap;
}

function textField(
	label: string,
	value: string,
	placeholder: string,
	onInput: (val: string) => void
): HTMLElement {
	const wrap = document.createElement("label");
	wrap.className = "pfield";
	const title = document.createElement("span");
	title.textContent = label;
	const inp = document.createElement("input");
	inp.type = "text";
	inp.value = value;
	inp.placeholder = placeholder;
	inp.addEventListener("change", () => onInput(inp.value));
	wrap.append(title, inp);
	return wrap;
}

function textareaField(
	label: string,
	value: string,
	placeholder: string,
	onInput: (val: string) => void
): HTMLElement {
	const wrap = document.createElement("label");
	wrap.className = "pfield pfield-area";
	const title = document.createElement("span");
	title.textContent = label;
	const ta = document.createElement("textarea");
	ta.rows = 2;
	ta.value = value;
	ta.placeholder = placeholder;
	ta.addEventListener("change", () => onInput(ta.value));
	wrap.append(title, ta);
	return wrap;
}

function toggleField(
	label: string,
	checked: boolean,
	onInput: (val: boolean) => void
): HTMLElement {
	const wrap = document.createElement("label");
	wrap.className = "pfield-toggle";
	const inp = document.createElement("input");
	inp.type = "checkbox";
	inp.checked = checked;
	inp.addEventListener("change", () => onInput(inp.checked));
	const txt = document.createElement("span");
	txt.textContent = label;
	wrap.append(inp, txt);
	return wrap;
}
