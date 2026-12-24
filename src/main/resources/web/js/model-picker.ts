import { PrefsState, VeniceModel } from "./types.js";

export interface ModelPickerCallbacks {
	onSelect: (modeKey: string, modelId: string) => void;
	onToggleFavorite: (modelId: string) => void;
	onTogglePrivacy: (privacyOnly: boolean) => void;
}

export class ModelPicker {
	private open = false;
	private currentModeKey = "chat";
	private models: VeniceModel[] = [];
	private prefs: PrefsState | null = null;
	private activeModelId = "";
	private selectedIndex = 0;
	private filtered: VeniceModel[] = [];

	constructor(
		private readonly btnEl: HTMLButtonElement,
		private readonly iconEl: HTMLElement,
		private readonly labelEl: HTMLElement,
		private readonly popupEl: HTMLElement,
		private readonly searchEl: HTMLInputElement,
		private readonly privacyEl: HTMLInputElement,
		private readonly listEl: HTMLElement,
		private readonly cb: ModelPickerCallbacks
	) {
		this.btnEl.addEventListener("click", (e) => {
			e.stopPropagation();
			this.toggle();
		});
		this.searchEl.addEventListener("input", () => {
			this.selectedIndex = 0;
			this.renderList();
		});
		this.privacyEl.addEventListener("change", () => {
			this.cb.onTogglePrivacy(this.privacyEl.checked);
			this.selectedIndex = 0;
			this.renderList();
		});
		this.searchEl.addEventListener("keydown", (e) => {
			if (e.key === "Escape") {
				e.preventDefault();
				this.close();
			} else if (e.key === "ArrowDown" && this.filtered.length > 0) {
				e.preventDefault();
				this.selectedIndex = (this.selectedIndex + 1) % this.filtered.length;
				this.renderList();
			} else if (e.key === "ArrowUp" && this.filtered.length > 0) {
				e.preventDefault();
				this.selectedIndex = (this.selectedIndex - 1 + this.filtered.length) % this.filtered.length;
				this.renderList();
			} else if (e.key === "Enter" && this.filtered[this.selectedIndex]) {
				e.preventDefault();
				const chosen = this.filtered[this.selectedIndex];
				this.cb.onSelect(this.currentModeKey, chosen.id);
				this.close();
			}
		});
		document.addEventListener("click", (e) => {
			if (this.open && !this.popupEl.contains(e.target as Node) && !this.btnEl.contains(e.target as Node)) {
				this.close();
			}
		});
	}

	isOpen(): boolean {
		return this.open;
	}

	setContext(
		modeKey: string | null,
		models: VeniceModel[],
		prefs: PrefsState,
		activeModelId: string
	): void {
		this.currentModeKey = modeKey ?? "";
		this.models = models;
		this.prefs = prefs;
		this.activeModelId = activeModelId;
		this.privacyEl.checked = prefs.privacyOnly;

		if (!modeKey) {
			this.btnEl.disabled = true;
			this.iconEl.textContent = "";
			this.labelEl.textContent = "No model needed";
			if (this.open) this.close();
			return;
		}
		this.btnEl.disabled = false;
		const active = models.find((m) => m.id === activeModelId);
		if (active) {
			this.iconEl.textContent = active.isE2EE ? "\u{1F510}" : active.isPrivate ? "\u{1F512}" : "\u{1F4CA}";
			this.labelEl.textContent = active.id;
			this.btnEl.title = `${active.id}\n${active.description}`;
		} else {
			this.iconEl.textContent = "\u2728";
			this.labelEl.textContent = activeModelId || "Select model";
			this.btnEl.title = activeModelId || "Select model";
		}
		if (this.open) this.renderList();
	}

	toggle(): void {
		if (this.btnEl.disabled) return;
		if (this.open) this.close();
		else this.show();
	}

	show(): void {
		if (this.btnEl.disabled) return;
		this.open = true;
		this.popupEl.classList.remove("hidden");
		this.searchEl.value = "";
		this.selectedIndex = 0;
		this.renderList();
		this.searchEl.focus();
	}

	close(): void {
		this.open = false;
		this.popupEl.classList.add("hidden");
	}

	private renderList(): void {
		const needle = this.searchEl.value.trim().toLowerCase();
		const privOnly = this.privacyEl.checked;
		const favs = new Set(this.prefs?.favorites ?? []);
		const recents = this.prefs?.recents?.[this.currentModeKey] ?? [];
		const recentRank = new Map(recents.map((id, idx) => [id, idx]));

		let matching = this.models.filter((m) => {
			if (privOnly && !m.isPrivate) return false;
			if (!needle) return true;
			const capsText = Object.keys(m.capabilities).filter((k) => m.capabilities[k] === true).join(" ").toLowerCase();
			return (
				m.id.toLowerCase().includes(needle) ||
				m.name.toLowerCase().includes(needle) ||
				m.description.toLowerCase().includes(needle) ||
				capsText.includes(needle)
			);
		});

		matching.sort((a, b) => {
			const af = favs.has(a.id) ? 0 : 1;
			const bf = favs.has(b.id) ? 0 : 1;
			if (af !== bf) return af - bf;
			const ar = recentRank.has(a.id) ? recentRank.get(a.id)! : 999;
			const br = recentRank.has(b.id) ? recentRank.get(b.id)! : 999;
			if (ar !== br) return ar - br;
			const at = a.traits.includes("default") ? 0 : 1;
			const bt = b.traits.includes("default") ? 0 : 1;
			if (at !== bt) return at - bt;
			return a.id.localeCompare(b.id);
		});

		this.filtered = matching;
		if (this.selectedIndex >= matching.length) this.selectedIndex = 0;
		this.listEl.textContent = "";

		if (matching.length === 0) {
			const empty = document.createElement("div");
			empty.className = "model-empty";
			empty.textContent = this.currentModeKey === "audio_music" && this.models.length === 0
				? "No music models loaded yet. Type a model id or click Refresh Live Catalog in Settings."
				: "No matching models.";
			this.listEl.appendChild(empty);
			if (this.currentModeKey === "audio_music" && needle) {
				const custom = document.createElement("button");
				custom.type = "button";
				custom.className = "model-row";
				custom.textContent = `Use custom model id: ${needle}`;
				custom.addEventListener("click", () => {
					this.cb.onSelect(this.currentModeKey, needle);
					this.close();
				});
				this.listEl.appendChild(custom);
			}
			return;
		}

		matching.forEach((m, idx) => {
			const row = document.createElement("div");
			row.className =
				"model-row" +
				(m.id === this.activeModelId ? " is-current" : "") +
				(idx === this.selectedIndex ? " is-selected" : "");

			const favBtn = document.createElement("button");
			favBtn.type = "button";
			favBtn.className = "model-fav-btn" + (favs.has(m.id) ? " active" : "");
			favBtn.textContent = favs.has(m.id) ? "\u2605" : "\u2606";
			favBtn.title = favs.has(m.id) ? "Unpin favorite" : "Pin favorite";
			favBtn.addEventListener("click", (e) => {
				e.stopPropagation();
				this.cb.onToggleFavorite(m.id);
			});

			const info = document.createElement("div");
			info.className = "model-info";

			const top = document.createElement("div");
			top.className = "model-top";
			const icon = document.createElement("span");
			icon.textContent = m.isE2EE ? "\u{1F510}" : m.isPrivate ? "\u{1F512}" : "\u{1F4CA}";
			const idSpan = document.createElement("span");
			idSpan.className = "model-id";
			idSpan.textContent = m.id;
			top.append(icon, idSpan);

			const badges = document.createElement("div");
			badges.className = "model-badges";
			if (recentRank.has(m.id) && recentRank.get(m.id)! < 3) badges.appendChild(makeBadge("recent", "accent"));
			if (m.traits.includes("default")) badges.appendChild(makeBadge("default", "teal"));
			if (m.deprecated) badges.appendChild(makeBadge("deprecated", "warn"));
			if (m.capabilities.supportsVision === true) badges.appendChild(makeBadge("vision"));
			if (m.capabilities.supportsReasoning === true) badges.appendChild(makeBadge("reasoning"));
			if (m.capabilities.supportsVideoInput === true) badges.appendChild(makeBadge("video-in"));
			if (m.capabilities.supportsAudioInput === true) badges.appendChild(makeBadge("audio-in"));
			if (m.capabilities.supportsXSearch === true) badges.appendChild(makeBadge("x-search"));
			if (m.constraints.audio === true || m.constraints.audio_configurable === true) badges.appendChild(makeBadge("audio"));
			if (m.voices.length > 0) badges.appendChild(makeBadge(`${m.voices.length} voices`));
			if (m.voiceCloning) badges.appendChild(makeBadge("cloning", "violet"));
			top.appendChild(badges);

			info.appendChild(top);
			if (m.description) {
				const desc = document.createElement("div");
				desc.className = "model-desc";
				desc.textContent = m.description;
				info.appendChild(desc);
			}

			row.append(favBtn, info);
			row.addEventListener("click", () => {
				this.cb.onSelect(this.currentModeKey, m.id);
				this.close();
			});
			this.listEl.appendChild(row);
		});

		const sel = this.listEl.querySelector(".model-row.is-selected") as HTMLElement | null;
		sel?.scrollIntoView({ block: "nearest" });
	}
}

function makeBadge(text: string, tone = ""): HTMLElement {
	const b = document.createElement("span");
	b.className = "mbadge" + (tone ? ` mbadge-${tone}` : "");
	b.textContent = text;
	return b;
}
