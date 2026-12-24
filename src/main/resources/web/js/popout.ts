import { fetchCell, requestOpenFile } from "./api.js";
import { renderCellBody } from "./renderers.js";

const refEl = document.getElementById("popout-ref")!;
const titleEl = document.getElementById("popout-title")!;
const statusEl = document.getElementById("popout-status")!;
const refreshBtn = document.getElementById("popout-refresh-btn") as HTMLButtonElement;
const bodyEl = document.getElementById("popout-body")!;
const lightboxEl = document.getElementById("lightbox")!;
const lightboxBackdrop = document.getElementById("lightbox-backdrop")!;
const lightboxImg = document.getElementById("lightbox-img") as HTMLImageElement;
const lightboxVideo = document.getElementById("lightbox-video") as HTMLVideoElement;
const lightboxCaption = document.getElementById("lightbox-caption")!;

const params = new URLSearchParams(window.location.search);
const cellId = Number(params.get("cellId"));

function toast(msg: string): void {
	statusEl.textContent = msg;
	statusEl.classList.remove("hidden");
	window.setTimeout(() => statusEl.classList.add("hidden"), 1800);
}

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
document.addEventListener("keydown", (e) => {
	if (e.key === "Escape" && !lightboxEl.classList.contains("hidden")) closeLightbox();
});

async function load(): Promise<void> {
	if (!Number.isInteger(cellId) || cellId <= 0) {
		titleEl.textContent = "Invalid cell id";
		return;
	}
	refEl.textContent = `@${cellId}`;
	const res = await fetchCell(cellId);
	bodyEl.textContent = "";
	if (!res.ok || !res.cell) {
		titleEl.textContent = res.error ?? "Not found";
		return;
	}
	const cell = res.cell;
	titleEl.textContent = cell.prompt || `${cell.mode}/${cell.subMode}`;
	document.title = `sandolo — @${cell.id}`;
	bodyEl.appendChild(
		renderCellBody(cell, {
			onInsertRef: () => toast("Use main window"),
			onContinueChat: () => toast("Use main window"),
			onRerun: () => toast("Use main window"),
			onSwitchModel: () => toast("Use main window"),
			onRetryPrompt: () => toast("Use main window"),
			onUseMedia: () => toast("Use main window"),
			onReadAloud: () => toast("Use main window"),
			onUseCharacter: () => toast("Use main window"),
			onOpenLightbox: openLightbox,
			onOpenFile: (mediaId, reveal) => void requestOpenFile({ mediaId, reveal }),
			onResumeJob: () => toast("Use main window"),
			onPopout: () => undefined,
			onToast: toast
		})
	);
}

refreshBtn.addEventListener("click", () => void load());
void load();
