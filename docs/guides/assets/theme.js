(() => {
    // Dokka's built-in switch writes this key. Both sections read the same preference.
    const themeKey = "dokka-dark-mode";
    const root = document.documentElement;
    const isGuide = root.hasAttribute("data-bs-theme");
    const guidesUrl = new URL("../", document.currentScript.src).href;

    function readDarkMode() {
        try {
            const saved = localStorage.getItem(themeKey);
            if (saved === null) localStorage.setItem(themeKey, "true");
            return saved !== "false";
        } catch {
            return true;
        }
    }

    function render(dark) {
        if (!isGuide) {
            root.classList.toggle("theme-dark", dark);
            return;
        }
        root.setAttribute("data-bs-theme", dark ? "dark" : "light");
        document.querySelectorAll("#hljs-light, #hljs-dark").forEach((sheet) => {
            sheet.disabled = dark === (sheet.id === "hljs-light");
        });
        document.querySelector("[data-doc-theme-toggle]")?.setAttribute("aria-pressed", String(dark));
    }

    // Set the theme before Dokka and MkDocs render the page.
    render(readDarkMode());

    document.addEventListener("DOMContentLoaded", () => {
        if (isGuide) {
            const toggle = document.querySelector("[data-doc-theme-toggle]");
            if (!toggle) return;
            toggle.setAttribute("aria-pressed", String(root.getAttribute("data-bs-theme") === "dark"));
            toggle.addEventListener("click", () => {
                const dark = root.getAttribute("data-bs-theme") !== "dark";
                try {
                    localStorage.setItem(themeKey, String(dark));
                } catch {
                    // The switch still works on this page when storage is unavailable.
                }
                render(dark);
            });
        } else {
            const brand = document.querySelector(".library-name--link");
            if (!brand) return;
            const link = document.createElement("a");
            link.className = "guides-link";
            link.textContent = "Руководства";
            link.href = guidesUrl;
            brand.after(link);
        }
    });

    window.addEventListener("pageshow", (event) => {
        if (event.persisted) render(readDarkMode());
    });
    window.addEventListener("storage", (event) => {
        if (event.key === themeKey) render(readDarkMode());
    });
})();
