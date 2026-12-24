/**
 * Lightweight safe Markdown renderer building DOM nodes directly (zero innerHTML).
 */
export function renderMarkdown(raw: string): HTMLElement {
	const root = document.createElement("div");
	root.className = "md-body";
	if (!raw) return root;

	const lines = raw.replace(/\r\n/g, "\n").split("\n");
	let i = 0;

	while (i < lines.length) {
		const line = lines[i];

		// Fenced code block
		const fence = line.match(/^```([\w.+-]*)\s*$/);
		if (fence) {
			const lang = fence[1] || "code";
			const codeLines: string[] = [];
			i++;
			while (i < lines.length && !lines[i].startsWith("```")) {
				codeLines.push(lines[i]);
				i++;
			}
			i++; // skip closing fence
			const wrap = document.createElement("div");
			wrap.className = "md-codeblock";
			const header = document.createElement("div");
			header.className = "md-code-header";
			const langEl = document.createElement("span");
			langEl.textContent = lang;
			const copyBtn = document.createElement("button");
			copyBtn.type = "button";
			copyBtn.className = "md-copy-btn";
			copyBtn.textContent = "Copy";
			const text = codeLines.join("\n");
			copyBtn.addEventListener("click", () => {
				void navigator.clipboard?.writeText(text).then(() => {
					copyBtn.textContent = "Copied";
					window.setTimeout(() => { copyBtn.textContent = "Copy"; }, 1200);
				});
			});
			header.append(langEl, copyBtn);
			const pre = document.createElement("pre");
			const code = document.createElement("code");
			code.textContent = text;
			pre.appendChild(code);
			wrap.append(header, pre);
			root.appendChild(wrap);
			continue;
		}

		// Heading
		const heading = line.match(/^(#{1,6})\s+(.*)$/);
		if (heading) {
			const level = Math.min(heading[1].length, 4);
			const h = document.createElement(`h${level}`);
			appendInline(h, heading[2]);
			root.appendChild(h);
			i++;
			continue;
		}

		// Horizontal rule
		if (/^(\*{3,}|-{3,}|_{3,})\s*$/.test(line)) {
			root.appendChild(document.createElement("hr"));
			i++;
			continue;
		}

		// Blockquote
		if (line.startsWith(">")) {
			const qLines: string[] = [];
			while (i < lines.length && lines[i].startsWith(">")) {
				qLines.push(lines[i].replace(/^>\s?/, ""));
				i++;
			}
			const bq = document.createElement("blockquote");
			appendInline(bq, qLines.join("\n"));
			root.appendChild(bq);
			continue;
		}

		// Simple Markdown Table
		if (
			line.includes("|") &&
			i + 1 < lines.length &&
			/^\s*\|?[\s:-]+\|[\s|:-]+\|?\s*$/.test(lines[i + 1])
		) {
			const headerCells = splitTableRow(line);
			i += 2;
			const table = document.createElement("table");
			table.className = "md-table";
			const thead = document.createElement("thead");
			const hr = document.createElement("tr");
			for (const c of headerCells) {
				const th = document.createElement("th");
				appendInline(th, c);
				hr.appendChild(th);
			}
			thead.appendChild(hr);
			table.appendChild(thead);
			const tbody = document.createElement("tbody");
			while (i < lines.length && lines[i].includes("|") && lines[i].trim() !== "") {
				const tr = document.createElement("tr");
				for (const c of splitTableRow(lines[i])) {
					const td = document.createElement("td");
					appendInline(td, c);
					tr.appendChild(td);
				}
				tbody.appendChild(tr);
				i++;
			}
			table.appendChild(tbody);
			root.appendChild(table);
			continue;
		}

		// Unordered list
		if (/^\s*[-*+]\s+/.test(line)) {
			const ul = document.createElement("ul");
			while (i < lines.length && /^\s*[-*+]\s+/.test(lines[i])) {
				const li = document.createElement("li");
				appendInline(li, lines[i].replace(/^\s*[-*+]\s+/, ""));
				ul.appendChild(li);
				i++;
			}
			root.appendChild(ul);
			continue;
		}

		// Ordered list
		if (/^\s*\d+[.)]\s+/.test(line)) {
			const ol = document.createElement("ol");
			while (i < lines.length && /^\s*\d+[.)]\s+/.test(lines[i])) {
				const li = document.createElement("li");
				appendInline(li, lines[i].replace(/^\s*\d+[.)]\s+/, ""));
				ol.appendChild(li);
				i++;
			}
			root.appendChild(ol);
			continue;
		}

		if (line.trim() === "") {
			i++;
			continue;
		}

		// Paragraph
		const pLines: string[] = [];
		while (
			i < lines.length &&
			lines[i].trim() !== "" &&
			!lines[i].startsWith("```") &&
			!lines[i].startsWith("#") &&
			!lines[i].startsWith(">") &&
			!/^\s*[-*+]\s+/.test(lines[i]) &&
			!/^\s*\d+[.)]\s+/.test(lines[i])
		) {
			pLines.push(lines[i]);
			i++;
		}
		const p = document.createElement("p");
		pLines.forEach((pl, idx) => {
			if (idx > 0) p.appendChild(document.createElement("br"));
			appendInline(p, pl);
		});
		root.appendChild(p);
	}

	return root;
}

function splitTableRow(row: string): string[] {
	return row.trim().replace(/^\|/, "").replace(/\|$/, "").split("|").map((s) => s.trim());
}

function appendInline(parent: HTMLElement, text: string): void {
	const tokenRegex = /(`[^`]+`|\*\*[^*]+\*\*|\*[^*]+\*|\[[^\]]+\]\(https?:\/\/[^)\s]+\))/g;
	let last = 0;
	let m: RegExpExecArray | null;
	while ((m = tokenRegex.exec(text)) !== null) {
		if (m.index > last) {
			parent.appendChild(document.createTextNode(text.slice(last, m.index)));
		}
		const tok = m[0];
		if (tok.startsWith("`")) {
			const code = document.createElement("code");
			code.className = "md-inline-code";
			code.textContent = tok.slice(1, -1);
			parent.appendChild(code);
		} else if (tok.startsWith("**")) {
			const strong = document.createElement("strong");
			strong.textContent = tok.slice(2, -2);
			parent.appendChild(strong);
		} else if (tok.startsWith("*")) {
			const em = document.createElement("em");
			em.textContent = tok.slice(1, -1);
			parent.appendChild(em);
		} else if (tok.startsWith("[")) {
			const linkMatch = tok.match(/^\[([^\]]+)\]\((https?:\/\/[^)\s]+)\)$/);
			if (linkMatch) {
				const a = document.createElement("a");
				a.href = linkMatch[2];
				a.target = "_blank";
				a.rel = "noopener noreferrer";
				a.textContent = linkMatch[1];
				parent.appendChild(a);
			} else {
				parent.appendChild(document.createTextNode(tok));
			}
		}
		last = tokenRegex.lastIndex;
	}
	if (last < text.length) {
		parent.appendChild(document.createTextNode(text.slice(last)));
	}
}
