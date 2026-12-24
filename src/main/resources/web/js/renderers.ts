import { requestOpenUrl } from "./api.js";
import { renderMarkdown } from "./markdown.js";
import { CellError, CellRecord, CharacterItem, ImageOutputItem, VeniceModel } from "./types.js";

export interface CellRenderActions {
	onInsertRef: (refText: string) => void;
	onContinueChat: (cell: CellRecord) => void;
	onRerun: (cell: CellRecord) => void;
	onSwitchModel: (modeKey: string, modelId: string) => void;
	onRetryPrompt: (prompt: string) => void;
	onUseMedia: (targetMode: "edit" | "video" | "audio" | "chat" | "tools", targetSubMode: string, media: {
		kind: "image" | "video" | "audio" | "file";
		mediaId: string;
		mediaUrl: string;
		filePath: string;
		name: string;
		cellId: number;
		itemIndex?: number;
	}, instantRun?: boolean) => void;
	onReadAloud: (text: string) => void;
	onUseCharacter: (slug: string, name: string) => void;
	onOpenLightbox: (url: string, caption: string, kind: "image" | "video") => void;
	onOpenFile: (mediaId: string, reveal: boolean) => void;
	onResumeJob: (cellId: number) => void;
	onPopout: (cellId: number) => void;
	onToast: (msg: string) => void;
}

function el<K extends keyof HTMLElementTagNameMap>(tag: K, className?: string, text?: string): HTMLElementTagNameMap[K] {
	const node = document.createElement(tag);
	if (className) node.className = className;
	if (text !== undefined) node.textContent = text;
	return node;
}

export function formatBytes(n?: number): string {
	if (!n || n <= 0) return "0 B";
	if (n < 1024) return `${n} B`;
	if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
	return `${(n / (1024 * 1024)).toFixed(2)} MB`;
}

export function renderErrorBox(err: CellError, cell: CellRecord, actions: CellRenderActions): HTMLElement {
	const box = el("div", "error-box");
	const msg = el("div", "error-msg", err.message);
	box.appendChild(msg);

	const meta: string[] = [];
	if (err.statusCode) meta.push(`HTTP ${err.statusCode}`);
	if (err.code) meta.push(err.code);
	if (err.creditsRefunded !== undefined) meta.push(`credits_refunded: ${String(err.creditsRefunded)}`);
	if (meta.length > 0) box.appendChild(el("div", "error-meta", meta.join(" · ")));

	const btns = el("div", "action-row");
	if (err.recommendedModel) {
		const b = el("button", "chip-btn chip-accent", `Switch to ${err.recommendedModel}`);
		b.type = "button";
		b.addEventListener("click", () => {
			const mk = cell.mode === "video" ? `video_${cell.subMode}` : cell.mode === "audio" ? `audio_${cell.subMode}` : cell.mode;
			actions.onSwitchModel(mk, err.recommendedModel!);
		});
		btns.appendChild(b);
	}
	if (err.suggestedPrompt) {
		const b = el("button", "chip-btn", "Try Suggested Prompt");
		b.type = "button";
		b.addEventListener("click", () => actions.onRetryPrompt(err.suggestedPrompt!));
		btns.appendChild(b);
	}
	if (cell.pendingJob) {
		const r = el("button", "chip-btn chip-accent", `Resume Queue ${cell.pendingJob.queueId.slice(0, 10)}`);
		r.type = "button";
		r.addEventListener("click", () => actions.onResumeJob(cell.id));
		btns.appendChild(r);
	}
	if (btns.childElementCount > 0) box.appendChild(btns);
	return box;
}

export function renderCellBody(cell: CellRecord, actions: CellRenderActions): HTMLElement {
	const wrap = el("div", "cell-content-wrap");

	// Deprecation warnings banner
	if (cell.warnings && cell.warnings.length > 0) {
		for (const w of cell.warnings) {
			const bar = el("div", "warn-banner");
			bar.appendChild(el("span", "", `\u26A0 ${w.message}`));
			if (w.replacement) {
				const sw = el("button", "chip-btn chip-warn", `Switch to ${w.replacement}`);
				sw.type = "button";
				sw.addEventListener("click", () => {
					const mk = cell.mode === "video" ? `video_${cell.subMode}` : cell.mode === "audio" ? `audio_${cell.subMode}` : cell.mode;
					actions.onSwitchModel(mk, w.replacement!);
				});
				bar.appendChild(sw);
			}
			wrap.appendChild(bar);
		}
	}

	if (cell.status === "error" && cell.error) {
		wrap.appendChild(renderErrorBox(cell.error, cell, actions));
		return wrap;
	}

	const view = cell.view ?? {};
	const kind = String(view.kind ?? cell.mode);

	switch (kind) {
		case "chat":
			wrap.appendChild(renderChatView(cell, view, actions));
			break;
		case "image":
			wrap.appendChild(renderImageView(cell, view, actions));
			break;
		case "video":
			wrap.appendChild(renderVideoView(cell, view, actions));
			break;
		case "audio":
			wrap.appendChild(renderAudioView(cell, view, actions));
			break;
		case "transcript":
			wrap.appendChild(renderTranscriptView(view, actions));
			break;
		case "search":
			wrap.appendChild(renderSearchView(view));
			break;
		case "scrape":
			wrap.appendChild(renderScrapeView(view, actions));
			break;
		case "parsed_doc":
			wrap.appendChild(renderParsedDocView(view, actions));
			break;
		case "embedding":
			wrap.appendChild(renderEmbeddingView(view, actions));
			break;
		case "characters":
			wrap.appendChild(renderCharactersView(view, actions));
			break;
		case "balance":
			wrap.appendChild(renderBalanceView(view, actions));
			break;
		case "usage":
			wrap.appendChild(renderUsageView(view));
			break;
		case "models":
			wrap.appendChild(renderModelsView(view, actions));
			break;
		case "mapping":
			wrap.appendChild(renderMappingView(view));
			break;
		case "help":
			wrap.appendChild(renderHelpView(actions));
			break;
		case "running":
			wrap.appendChild(renderRunningProgress("Starting...", 8));
			break;
		default:
			wrap.appendChild(renderJsonBlock(view.data ?? view));
			break;
	}

	return wrap;
}

export function renderRunningProgress(message: string, percent = 15): HTMLElement {
	const wrap = el("div", "progress-wrap");
	const bar = el("div", "progress-bar");
	const fill = el("div", "progress-fill");
	fill.style.width = `${Math.max(4, Math.min(100, percent))}%`;
	bar.appendChild(fill);
	const label = el("span", "progress-label", message);
	wrap.append(bar, label);
	return wrap;
}

function renderChatView(cell: CellRecord, view: Record<string, unknown>, actions: CellRenderActions): HTMLElement {
	const container = el("div", "chat-view");
	if (typeof view.teeNotice === "string" && view.teeNotice) {
		container.appendChild(el("div", "info-pill-inline", `\u{1F6E1} ${view.teeNotice}`));
	}
	if (typeof view.characterSlug === "string" && view.characterSlug) {
		container.appendChild(el("div", "info-pill-inline", `\u{1F3AD} character: ${view.characterSlug}`));
	}

	// Collapsible thinking / reasoning block
	const reasoning = String(view.reasoning ?? "");
	const reasoningBox = el("details", "thinking-block" + (reasoning ? "" : " hidden"));
	const summary = el("summary", "", cell.status === "running" ? "Thinking..." : "Reasoning trace");
	const reasoningBody = el("pre", "thinking-body", reasoning);
	reasoningBox.append(summary, reasoningBody);
	container.appendChild(reasoningBox);

	const content = String(view.content ?? "");
	const answerEl = el("div", "chat-answer");
	if (cell.status === "running" && !content && !reasoning) {
		answerEl.appendChild(el("span", "muted pulse", "Waiting for stream..."));
	} else {
		answerEl.appendChild(renderMarkdown(content));
	}
	container.appendChild(answerEl);

	// Citations
	const citations = Array.isArray(view.citations) ? view.citations : [];
	if (citations.length > 0) {
		const citWrap = el("div", "citations-strip");
		citWrap.appendChild(el("span", "cit-label", "Sources:"));
		citations.forEach((c: unknown, i: number) => {
			if (!c || typeof c !== "object") return;
			const obj = c as Record<string, unknown>;
			const url = String(obj.url ?? "");
			const title = String(obj.title ?? url ?? `Source ${i + 1}`);
			if (url.startsWith("http")) {
				const a = document.createElement("a");
				a.className = "cit-chip";
				a.href = url;
				a.target = "_blank";
				a.rel = "noopener noreferrer";
				a.textContent = title.slice(0, 36);
				citWrap.appendChild(a);
			}
		});
		container.appendChild(citWrap);
	}

	// Usage + action bar
	if (cell.status !== "running") {
		const foot = el("div", "cell-footer-bar");
		const usage = view.usage as Record<string, unknown> | undefined;
		if (usage) {
			const pTok = usage.prompt_tokens ?? usage.input_tokens ?? 0;
			const cTok = usage.completion_tokens ?? usage.output_tokens ?? 0;
			const tTok = usage.total_tokens ?? Number(pTok) + Number(cTok);
			foot.appendChild(el("span", "usage-pill", `${String(pTok)} in · ${String(cTok)} out · ${String(tTok)} tok`));
		}
		if (view.finishReason) {
			foot.appendChild(el("span", "usage-pill", `finish: ${String(view.finishReason)}`));
		}
		const spacer = el("div", "spacer");
		foot.appendChild(spacer);

		const contBtn = el("button", "chip-btn chip-accent", "Continue");
		contBtn.type = "button";
		contBtn.addEventListener("click", () => actions.onContinueChat(cell));
		const copyBtn = el("button", "chip-btn", "Copy");
		copyBtn.type = "button";
		copyBtn.addEventListener("click", () => {
			void navigator.clipboard?.writeText(content).then(() => actions.onToast("Copied response"));
		});
		const ttsBtn = el("button", "chip-btn", "Read Aloud");
		ttsBtn.type = "button";
		ttsBtn.addEventListener("click", () => actions.onReadAloud(content.slice(0, 3500)));
		foot.append(contBtn, copyBtn, ttsBtn);
		container.appendChild(foot);
	}

	return container;
}

function renderImageView(cell: CellRecord, view: Record<string, unknown>, actions: CellRenderActions): HTMLElement {
	const images = (Array.isArray(view.images) ? view.images : []) as ImageOutputItem[];
	const grid = el("div", "image-grid" + (images.length === 1 ? " single" : ""));
	images.forEach((img, idx) => {
		const card = el("div", "image-card");
		const imgEl = document.createElement("img");
		imgEl.src = img.mediaUrl;
		imgEl.alt = cell.prompt || img.fileName;
		imgEl.loading = "lazy";
		imgEl.addEventListener("click", () => actions.onOpenLightbox(img.mediaUrl, `${cell.model} · ${img.fileName}`, "image"));
		card.appendChild(imgEl);

		const meta = el("div", "media-meta-row");
		meta.appendChild(el("span", "muted mono-xs", `${img.format.toUpperCase()} · ${formatBytes(img.sizeBytes)}`));
		if (view.seed !== undefined && view.seed !== null) {
			meta.appendChild(el("span", "muted mono-xs", `seed ${String(view.seed)}`));
		}
		card.appendChild(meta);

		const row = el("div", "action-row");
		const payload = {
			kind: "image" as const,
			mediaId: img.mediaId,
			mediaUrl: img.mediaUrl,
			filePath: img.filePath,
			name: img.fileName,
			cellId: cell.id,
			itemIndex: idx
		};
		row.append(
			miniBtn("Edit", () => actions.onUseMedia("edit", "edit", payload), true),
			miniBtn("Animate (I2V)", () => actions.onUseMedia("video", "i2v", payload)),
			miniBtn("Upscale 2×", () => actions.onUseMedia("edit", "upscale", payload, true)),
			miniBtn("Remove BG", () => actions.onUseMedia("edit", "bg_remove", payload, true)),
			miniBtn("Chat", () => actions.onUseMedia("chat", "chat", payload)),
			miniBtn("Open", () => actions.onOpenFile(img.mediaId, false)),
			miniBtn("Folder", () => actions.onOpenFile(img.mediaId, true))
		);
		card.appendChild(row);
		grid.appendChild(card);
	});
	return grid;
}

function renderVideoView(cell: CellRecord, view: Record<string, unknown>, actions: CellRenderActions): HTMLElement {
	const wrap = el("div", "video-card");
	const mediaUrl = String(view.mediaUrl ?? "");
	const mediaId = String(view.mediaId ?? "");
	const filePath = String(view.filePath ?? "");
	const fileName = String(view.fileName ?? "video.mp4");

	const vid = document.createElement("video");
	vid.controls = true;
	vid.playsInline = true;
	vid.preload = "metadata";
	vid.src = mediaUrl;
	wrap.appendChild(vid);

	const meta = el("div", "media-meta-row");
	meta.appendChild(el("span", "muted mono-xs", `${fileName} · ${formatBytes(Number(view.sizeBytes ?? 0))}`));
	if (typeof view.quoteUsd === "number") meta.appendChild(el("span", "usage-pill", `est. $${view.quoteUsd.toFixed(2)}`));
	if (view.remoteCleaned === true) meta.appendChild(el("span", "usage-pill", "remote cleaned"));
	wrap.appendChild(meta);

	const payload = { kind: "video" as const, mediaId, mediaUrl, filePath, name: fileName, cellId: cell.id };
	const row = el("div", "action-row");
	row.append(
		miniBtn("Fullscreen", () => actions.onOpenLightbox(mediaUrl, `${cell.model} · ${fileName}`, "video"), true),
		miniBtn("Transcribe", () => actions.onUseMedia("audio", "stt", payload, true)),
		miniBtn("Extend", () => actions.onUseMedia("video", "extend", payload)),
		miniBtn("Upscale", () => actions.onUseMedia("video", "upscale", payload)),
		miniBtn("Open", () => actions.onOpenFile(mediaId, false)),
		miniBtn("Folder", () => actions.onOpenFile(mediaId, true))
	);
	wrap.appendChild(row);
	return wrap;
}

function renderAudioView(cell: CellRecord, view: Record<string, unknown>, actions: CellRenderActions): HTMLElement {
	const wrap = el("div", "audio-card");
	const mediaUrl = String(view.mediaUrl ?? "");
	const mediaId = String(view.mediaId ?? "");
	const filePath = String(view.filePath ?? "");
	const fileName = String(view.fileName ?? "audio.mp3");

	const audio = document.createElement("audio");
	audio.controls = true;
	audio.src = mediaUrl;
	wrap.appendChild(audio);

	const meta = el("div", "media-meta-row");
	const infoParts = [fileName, formatBytes(Number(view.sizeBytes ?? 0))];
	if (view.voice) infoParts.push(`voice: ${String(view.voice)}`);
	meta.appendChild(el("span", "muted mono-xs", infoParts.join(" · ")));
	if (typeof view.quoteUsd === "number") meta.appendChild(el("span", "usage-pill", `est. $${view.quoteUsd.toFixed(2)}`));
	wrap.appendChild(meta);

	const payload = { kind: "audio" as const, mediaId, mediaUrl, filePath, name: fileName, cellId: cell.id };
	const row = el("div", "action-row");
	row.append(
		miniBtn("Transcribe", () => actions.onUseMedia("audio", "stt", payload, true)),
		miniBtn("Open", () => actions.onOpenFile(mediaId, false)),
		miniBtn("Folder", () => actions.onOpenFile(mediaId, true))
	);
	wrap.appendChild(row);
	return wrap;
}

function renderTranscriptView(view: Record<string, unknown>, actions: CellRenderActions): HTMLElement {
	const wrap = el("div", "text-result-card");
	const text = String(view.text ?? "");
	const meta = el("div", "media-meta-row");
	meta.appendChild(el("span", "muted mono-xs", `Source: ${String(view.sourceName ?? "")}` + (typeof view.duration === "number" ? ` · ${view.duration.toFixed(2)}s` : "")));
	meta.appendChild(miniBtn("Copy", () => void navigator.clipboard?.writeText(text).then(() => actions.onToast("Copied transcript"))));
	wrap.append(meta, el("div", "transcript-text", text));

	const ts = view.timestamps as { segment?: Array<{ start: number; end: number; text: string }> } | null | undefined;
	if (ts?.segment && ts.segment.length > 0) {
		const det = el("details", "thinking-block");
		det.appendChild(el("summary", "", `Segments (${ts.segment.length})`));
		const tbl = el("table", "data-table");
		const tbody = document.createElement("tbody");
		for (const seg of ts.segment) {
			const tr = document.createElement("tr");
			tr.append(
				el("td", "mono-xs muted", `${seg.start.toFixed(2)}s – ${seg.end.toFixed(2)}s`),
				el("td", "", seg.text)
			);
			tbody.appendChild(tr);
		}
		tbl.appendChild(tbody);
		det.appendChild(tbl);
		wrap.appendChild(det);
	}
	return wrap;
}

function renderSearchView(view: Record<string, unknown>): HTMLElement {
	const wrap = el("div", "search-results");
	const results = (Array.isArray(view.results) ? view.results : []) as Array<Record<string, unknown>>;
	wrap.appendChild(el("div", "muted mono-xs", `Provider: ${String(view.provider ?? "exa")} · ${results.length} results`));
	if (results.length === 0) {
		wrap.appendChild(el("div", "muted", "No results returned."));
		return wrap;
	}
	for (const r of results) {
		const card = el("div", "search-hit");
		const url = String(r.url ?? "");
		if (url.startsWith("http")) {
			const a = document.createElement("a");
			a.className = "search-title";
			a.href = url;
			a.target = "_blank";
			a.rel = "noopener noreferrer";
			a.textContent = String(r.title ?? url);
			card.appendChild(a);
			card.appendChild(el("div", "search-url mono-xs", url + (r.date ? ` · ${String(r.date)}` : "")));
		} else {
			card.appendChild(el("div", "search-title", String(r.title ?? "Result")));
		}
		if (r.content) card.appendChild(el("div", "search-snippet", String(r.content)));
		wrap.appendChild(card);
	}
	return wrap;
}

function renderScrapeView(view: Record<string, unknown>, actions: CellRenderActions): HTMLElement {
	const wrap = el("div", "text-result-card");
	const content = String(view.content ?? "");
	const meta = el("div", "media-meta-row");
	meta.appendChild(el("span", "muted mono-xs", String(view.url ?? "")));
	meta.appendChild(miniBtn("Copy MD", () => void navigator.clipboard?.writeText(content).then(() => actions.onToast("Copied Markdown"))));
	wrap.append(meta, renderMarkdown(content));
	return wrap;
}

function renderParsedDocView(view: Record<string, unknown>, actions: CellRenderActions): HTMLElement {
	const wrap = el("div", "text-result-card");
	const text = String(view.text ?? "");
	const meta = el("div", "media-meta-row");
	meta.appendChild(el("span", "muted mono-xs", `${String(view.fileName ?? "document")} · ${String(view.tokens ?? 0)} tokens`));
	meta.appendChild(miniBtn("Copy Text", () => void navigator.clipboard?.writeText(text).then(() => actions.onToast("Copied parsed text"))));
	wrap.append(meta, el("pre", "doc-text", text));
	return wrap;
}

function renderEmbeddingView(view: Record<string, unknown>, actions: CellRenderActions): HTMLElement {
	const wrap = el("div", "text-result-card");
	const preview = Array.isArray(view.preview) ? view.preview : [];
	const info = `Encoding: ${String(view.encodingFormat ?? "float")} · Size: ${String(view.dimensions ?? 0)}`;
	const txt = preview.length > 0 ? `[${preview.map((n) => Number(n).toFixed(5)).join(", ")}, ...]` : String(view.raw ?? "");
	wrap.append(el("div", "muted mono-xs", info), el("pre", "doc-text", txt));
	wrap.appendChild(miniBtn("Copy Preview", () => void navigator.clipboard?.writeText(txt).then(() => actions.onToast("Copied"))));
	return wrap;
}

function renderCharactersView(view: Record<string, unknown>, actions: CellRenderActions): HTMLElement {
	const chars = (Array.isArray(view.characters) ? view.characters : []) as CharacterItem[];
	const grid = el("div", "chars-grid");
	for (const ch of chars) {
		grid.appendChild(buildCharacterCard(ch, actions.onUseCharacter));
	}
	if (chars.length === 0) grid.appendChild(el("div", "muted", "No characters found."));
	return grid;
}

export function buildCharacterCard(ch: CharacterItem, onPick: (slug: string, name: string) => void): HTMLElement {
	const card = el("div", "char-card");
	const head = el("div", "char-head");
	head.appendChild(el("div", "char-name", ch.name));
	head.appendChild(el("div", "mono-xs muted", ch.slug));
	card.appendChild(head);
	if (ch.description) card.appendChild(el("div", "char-desc", ch.description));
	const foot = el("div", "char-foot");
	if (ch.stats?.averageRating) foot.appendChild(el("span", "usage-pill", `\u2605 ${ch.stats.averageRating.toFixed(1)}`));
	if (ch.adult) foot.appendChild(el("span", "usage-pill", "18+"));
	const btn = miniBtn("Use in Chat", () => onPick(ch.slug, ch.name), true);
	foot.append(el("div", "spacer"), btn);
	card.appendChild(foot);
	return card;
}

function renderBalanceView(view: Record<string, unknown>, actions: CellRenderActions): HTMLElement {
	const bal = (view.balance ?? {}) as Record<string, unknown>;
	const balances = (bal.balances ?? {}) as Record<string, number | null>;
	const limits = (view.rateLimits ?? null) as Record<string, unknown> | null;
	const apiTier = (limits?.apiTier ?? null) as Record<string, unknown> | null;
	const wrap = el("div", "balance-view");
	const cards = el("div", "stat-grid");
	cards.append(
		statCard("USD Balance", balances.usd != null ? `$${Number(balances.usd).toFixed(4)}` : "—"),
		statCard("DIEM Balance", balances.diem != null ? Number(balances.diem).toFixed(4) : "—")
	);
	if (bal.diemEpochAllocation != null) {
		cards.appendChild(statCard("DIEM Epoch Alloc", String(bal.diemEpochAllocation)));
	} else if (apiTier?.id != null) {
		cards.appendChild(statCard("API Tier", String(apiTier.id)));
	}
	if (bal.consumptionCurrency != null) {
		cards.appendChild(statCard("Currency", String(bal.consumptionCurrency)));
	} else if (limits?.nextEpochBegins != null) {
		cards.appendChild(statCard("Next Epoch", String(limits.nextEpochBegins).slice(0, 10)));
	}
	wrap.appendChild(cards);
	if (typeof view.note === "string" && view.note) {
		wrap.appendChild(el("div", "info-pill-inline", view.note));
	}
	const actionRow = el("div", "action-row");
	actionRow.appendChild(
		miniBtn("Open Venice API Settings \u2197", () => {
			void requestOpenUrl("https://venice.ai/settings/api").then((res) => {
				if (!res.ok) actions.onToast(res.error ?? "Could not open browser");
			});
		}, true)
	);
	wrap.appendChild(actionRow);
	if (limits) {
		const det = el("details", "thinking-block");
		det.append(el("summary", "", "API Key Rate Limits"), renderJsonBlock(limits));
		wrap.appendChild(det);
	}
	return wrap;
}

function renderUsageView(view: Record<string, unknown>): HTMLElement {
	const entries = (Array.isArray(view.entries) ? view.entries : []) as Array<Record<string, unknown>>;
	if (entries.length === 0) return el("div", "muted", "No usage history entries returned.");
	const tbl = el("table", "data-table");
	const thead = document.createElement("thead");
	const hr = document.createElement("tr");
	for (const h of ["Time", "SKU", "Units", "Amount", "Notes"]) hr.appendChild(el("th", "", h));
	thead.appendChild(hr);
	tbl.appendChild(thead);
	const tbody = document.createElement("tbody");
	for (const e of entries) {
		const tr = document.createElement("tr");
		tr.append(
			el("td", "mono-xs muted", String(e.timestamp ?? "").slice(0, 19).replace("T", " ")),
			el("td", "mono-xs", String(e.sku ?? "")),
			el("td", "mono-xs", String(e.units ?? "")),
			el("td", "mono-xs", `${String(e.amount ?? "")} ${String(e.currency ?? "")}`),
			el("td", "muted", String(e.notes ?? ""))
		);
		tbody.appendChild(tr);
	}
	tbl.appendChild(tbody);
	const scroll = el("div", "table-scroll");
	scroll.appendChild(tbl);
	return scroll;
}

function renderModelsView(view: Record<string, unknown>, actions: CellRenderActions): HTMLElement {
	const models = (Array.isArray(view.models) ? view.models : []) as VeniceModel[];
	const wrap = el("div", "models-view");
	wrap.appendChild(el("div", "muted mono-xs", `Source: ${String(view.source ?? "")} · ${models.length} models`));
	const tbl = el("table", "data-table");
	const thead = document.createElement("thead");
	const hr = document.createElement("tr");
	for (const h of ["", "ID", "Mode", "Privacy", "Use"]) hr.appendChild(el("th", "", h));
	thead.appendChild(hr);
	tbl.appendChild(thead);
	const tbody = document.createElement("tbody");
	for (const m of models.slice(0, 250)) {
		const tr = document.createElement("tr");
		const useBtn = miniBtn("Select", () => actions.onSwitchModel(m.modeKey, m.id), true);
		const tdBtn = document.createElement("td");
		tdBtn.appendChild(useBtn);
		tr.append(
			el("td", "", m.isE2EE ? "\u{1F510}" : m.isPrivate ? "\u{1F512}" : "\u{1F4CA}"),
			el("td", "mono-xs", m.id),
			el("td", "mono-xs muted", m.modeKey),
			el("td", "mono-xs muted", m.privacy),
			tdBtn
		);
		tbody.appendChild(tr);
	}
	tbl.appendChild(tbody);
	const scroll = el("div", "table-scroll");
	scroll.appendChild(tbl);
	wrap.appendChild(scroll);
	return wrap;
}

function renderMappingView(view: Record<string, unknown>): HTMLElement {
	const wrap = el("div", "text-result-card");
	wrap.append(el("div", "muted mono-xs", String(view.title ?? "Mapping")), renderJsonBlock(view.mappings ?? {}));
	return wrap;
}

function renderHelpView(actions: CellRenderActions): HTMLElement {
	const cmds: Array<[string, string]> = [
		["/img <prompt>", "Generate image(s)"],
		["/edit <prompt>", "Edit attached or @N image"],
		["/multiedit <prompt>", "Multi-image edit (1–3 layers)"],
		["/upscale", "Upscale attached or @N image (2x/4x)"],
		["/bg", "Remove image background (transparent PNG)"],
		["/vid <prompt>", "Text-to-video generation"],
		["/i2v <prompt>", "Image-to-video from attached / @N image"],
		["/r2v <prompt>", "Reference-to-video"],
		["/v2v <prompt>", "Video-to-video / edit"],
		["/extend <prompt>", "Extend an existing video"],
		["/vupscale", "Upscale / restore video"],
		["/tts <text>", "Text-to-speech"],
		["/music <prompt>", "Music / SFX async generation"],
		["/stt", "Transcribe audio or MP4/WebM video"],
		["/search <query>", "Dedicated web search (no LLM)"],
		["/scrape <url>", "Scrape webpage to Markdown"],
		["/parse <path>", "Parse PDF/DOCX/XLSX/TXT"],
		["/embed <text>", "Generate vector embeddings"],
		["/responses <prompt>", "Venice alpha Responses API"],
		["/characters [q]", "Browse Venice character personas"],
		["/balance", "Show USD/DIEM balance & rate limits"],
		["/usage", "Show recent billing usage history"],
		["/models [filter]", "Search catalog & click to select"],
		["/traits", "Show model traits mapping"],
		["/compat", "Show OpenAI compatibility mapping"],
		["/crypto", "List Crypto RPC networks"],
		["/clear", "Clear notebook cells"]
	];
	const grid = el("div", "help-grid");
	for (const [cmd, desc] of cmds) {
		const row = el("button", "help-item");
		row.type = "button";
		row.append(el("span", "mono-xs accent-txt", cmd), el("span", "muted", desc));
		row.addEventListener("click", () => actions.onInsertRef(cmd.split(" ")[0] + " "));
		grid.appendChild(row);
	}
	return grid;
}

function renderJsonBlock(data: unknown): HTMLElement {
	const pre = el("pre", "doc-text", JSON.stringify(data, null, 2));
	return pre;
}

function statCard(label: string, val: string): HTMLElement {
	const c = el("div", "stat-card");
	c.append(el("div", "stat-label", label), el("div", "stat-value", val));
	return c;
}

function miniBtn(label: string, onClick: () => void, accent = false): HTMLButtonElement {
	const b = el("button", "chip-btn" + (accent ? " chip-accent" : ""), label);
	b.type = "button";
	b.addEventListener("click", onClick);
	return b;
}
