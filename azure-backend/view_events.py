"""Local viewer for downloaded Sensor Monitor JSON events; no Azure access."""
import argparse
import base64
import csv
import ctypes
import io
import json
import sys
from datetime import datetime, timezone
from pathlib import Path
import tkinter as tk
from tkinter import filedialog, font as tkfont, ttk

from PIL import Image, ImageTk
from distance_format import centimetres


def configure_display():
    # Keep Tk coordinates and text sharp on Windows displays with scaling enabled.
    if sys.platform == "win32":
        try:
            ctypes.windll.shcore.SetProcessDpiAwareness(1)
        except (AttributeError, OSError):
            pass


def load_event(path):
    if path.stat().st_size > 2 * 1024 * 1024:
        raise ValueError("Plik jest zbyt duży (limit 2 MB).")
    data = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(data, dict) or type(data.get("schema")) is not int or data["schema"] != 1:
        raise ValueError("Nieobsługiwany format zdarzenia; oczekiwano schema=1.")
    issues, photo, jpeg = [], None, None
    values = data.get("distancesMm")
    if values is not None and not (isinstance(values, list) and len(values) == 64 and
            all(type(v) is int and -32768 <= v <= 32767 for v in values)):
        issues.append("Nieprawidłowa mapa: wymagane 64 całkowite odległości w mm.")
        values = None
    if data.get("jpegBase64") is not None:
        try:
            raw = base64.b64decode(data["jpegBase64"], validate=True)
            if not 4 <= len(raw) <= 32768:
                raise ValueError("Nieprawidłowy rozmiar JPEG.")
            with Image.open(io.BytesIO(raw)) as image:
                if image.format != "JPEG" or not (1 <= image.width <= 320 and 1 <= image.height <= 320):
                    raise ValueError("Nieprawidłowy format lub rozdzielczość JPEG.")
                image.load()
                photo = image.convert("RGB")
            jpeg = raw
        except (ValueError, OSError, TypeError, Image.DecompressionBombError):
            issues.append("Nie można odczytać zdjęcia JPEG / Base64.")
    if values is None:
        issues.append("Brak poprawnej mapy ToF.")
    if photo is None:
        issues.append("Brak poprawnego zdjęcia.")
    return data, values, photo, jpeg, issues


def received_time(value):
    if type(value) is not int or value < 0:
        return "Brak poprawnej daty odbioru"
    try:
        stamp = datetime.fromtimestamp(value / 1000, timezone.utc).astimezone()
        return stamp.strftime("%d.%m.%Y %H:%M:%S") + f" (UTC{stamp.strftime('%z')})"
    except (ValueError, OverflowError, OSError):
        return "Nieprawidłowa data odbioru"


def cell_color(mm):
    # Fixed scale allows comparing files. Only colors saturate, never labels.
    t = max(0, min(1, mm / 4000))
    stops = ((39, 73, 116), (43, 158, 148), (245, 211, 79))
    a, b = (stops[0], stops[1]) if t <= .5 else (stops[1], stops[2])
    fraction = t * 2 if t <= .5 else (t - .5) * 2
    rgb = tuple(round(x + (y - x) * fraction) for x, y in zip(a, b))
    color = "#%02x%02x%02x" % rgb
    text = "#ffffff" if .2126*rgb[0] + .7152*rgb[1] + .0722*rgb[2] < 140 else "#15272b"
    return color, text


class EventViewer:
    def __init__(self, root, paths=()):
        self.root = root
        self.paths, self.index, self.folder = [], 0, None
        self.values = self.photo = self.jpeg = self.tk_photo = None
        root.title("Sensor Monitor — pliki z Azure")
        root.geometry("1160x790")
        root.minsize(880, 660)
        root.columnconfigure(0, weight=1)
        root.rowconfigure(3, weight=1)
        toolbar = ttk.Frame(root, padding=10)
        toolbar.grid(row=0, column=0, sticky="ew")
        ttk.Button(toolbar, text="Otwórz JSON…", command=self.open_files).pack(side="left")
        ttk.Button(toolbar, text="Otwórz folder…", command=self.open_folder).pack(side="left", padx=6)
        ttk.Button(toolbar, text="Odśwież", command=self.refresh).pack(side="left")
        self.previous = ttk.Button(toolbar, text="◀", width=4, command=lambda: self.move(-1))
        self.previous.pack(side="left", padx=(18, 3))
        self.next = ttk.Button(toolbar, text="▶", width=4, command=lambda: self.move(1))
        self.next.pack(side="left")
        self.counter = ttk.Label(toolbar, text="0 / 0")
        self.counter.pack(side="left", padx=12)
        self.file_label = ttk.Label(root, padding=(12, 0), wraplength=1000)
        self.file_label.grid(row=1, column=0, sticky="ew")
        self.metadata = ttk.Label(root, padding=12, justify="left", wraplength=1000)
        self.metadata.grid(row=2, column=0, sticky="ew")
        body = ttk.Frame(root, padding=(12, 0))
        body.grid(row=3, column=0, sticky="nsew")
        body.columnconfigure(0, weight=1, uniform="panels")
        body.columnconfigure(1, weight=1, uniform="panels")
        body.rowconfigure(1, weight=1)
        ttk.Label(body, text="Zdjęcie JPEG", font=("Segoe UI", 12, "bold")).grid(row=0, column=0, sticky="w")
        map_title = ttk.Label(body, text="VL53L5CX · odległość [cm]", font=("Segoe UI", 12, "bold"))
        map_title.grid(row=0, column=1, sticky="w")
        self.photo_canvas = tk.Canvas(body, bg="#eef2f3", highlightthickness=0, width=400, height=400)
        self.photo_canvas.grid(row=1, column=0, sticky="nsew", padx=(0, 12), pady=8)
        self.map_canvas = tk.Canvas(body, bg="white", highlightthickness=0, width=400, height=400)
        self.map_canvas.grid(row=1, column=1, sticky="nsew", pady=8)
        self.photo_canvas.bind("<Configure>", lambda _: self.draw_photo())
        self.map_canvas.bind("<Configure>", lambda _: self.draw_map())
        self.photo_info = ttk.Label(body)
        self.photo_info.grid(row=2, column=0, sticky="w")
        legend = ttk.Label(body, text="Stała skala: 0–400 cm")
        legend.grid(row=2, column=1, sticky="w")
        body.bind("<Configure>", lambda e: (map_title.configure(wraplength=max(100, e.width//2-20)),
                                            legend.configure(wraplength=max(100, e.width//2-20))))
        footer = ttk.Frame(root, padding=12)
        footer.grid(row=4, column=0, sticky="ew")
        self.save_photo = ttk.Button(footer, text="Zapisz JPEG…", command=self.export_photo)
        self.save_photo.pack(side="left")
        self.save_csv = ttk.Button(footer, text="Zapisz mapę CSV…", command=self.export_csv)
        self.save_csv.pack(side="left", padx=6)
        self.status = ttk.Label(root, padding=(12, 0, 12, 12), wraplength=1000, foreground="#954412")
        self.status.grid(row=5, column=0, sticky="ew")
        root.bind("<Configure>", self.resize_labels)
        root.bind("<Left>", lambda _: self.move(-1))
        root.bind("<Right>", lambda _: self.move(1))
        self.set_paths(paths)

    def resize_labels(self, event):
        if event.widget == self.root:
            for label in (self.file_label, self.metadata, self.status):
                label.configure(wraplength=max(300, event.width-30))

    def set_paths(self, paths, selected=None):
        self.paths = sorted(set(Path(p).resolve() for p in paths), key=lambda p: str(p).casefold())
        self.index = self.paths.index(selected) if selected in self.paths else 0
        self.show()

    def open_files(self):
        paths = filedialog.askopenfilenames(title="Wybierz pliki zdarzeń", filetypes=[("Zdarzenia JSON", "*.json")])
        if paths:
            self.folder = None
            self.set_paths(paths)

    def open_folder(self):
        folder = filedialog.askdirectory(title="Folder pobranych plików JSON")
        if folder:
            self.folder = Path(folder)
            self.set_paths(self.folder.glob("*.json"))

    def refresh(self):
        if self.folder:
            selected = self.paths[self.index] if self.paths else None
            self.set_paths(self.folder.glob("*.json"), selected)
        else:
            self.show()

    def move(self, delta):
        if 0 <= self.index + delta < len(self.paths):
            self.index += delta
            self.show()

    def show(self):
        # Clear both panels before loading so corrupt files cannot show stale data.
        self.values = self.photo = self.jpeg = self.tk_photo = None
        self.status.configure(text="")
        self.photo_info.configure(text="")
        self.metadata.configure(text="")
        self.file_label.configure(text="Nie wybrano pliku")
        self.previous.configure(state="normal" if self.index > 0 else "disabled")
        self.next.configure(state="normal" if self.index + 1 < len(self.paths) else "disabled")
        self.counter.configure(text=f"{self.index+1 if self.paths else 0} / {len(self.paths)}")
        if self.paths:
            path = self.paths[self.index]
            self.file_label.configure(text=path.name)
            try:
                data, self.values, self.photo, self.jpeg, issues = load_event(path)
                uptime = data.get("uptimeMs")
                elapsed = f"{uptime/1000:.3f} s" if type(uptime) is int and uptime >= 0 else "brak"
                self.metadata.configure(text=(f"ID firmware: {data.get('eventId', '?')}  |  PIR: {data.get('pir', '?')}\n"
                    f"Odbiór na telefonie: {received_time(data.get('receivedAtMs'))}  |  Czas od startu płytki: {elapsed}\n"
                    f"ToF: stan {data.get('tofState', '?')}, błąd {data.get('tofError', '?')}  |  "
                    f"Kamera: stan {data.get('cameraState', '?')}, błąd {data.get('cameraError', '?')}"))
                if self.photo:
                    self.photo_info.configure(text=f"{self.photo.width} × {self.photo.height} px · {len(self.jpeg):,} B")
                self.status.configure(text="  ".join(issues))
            except (ValueError, OSError, TypeError) as exc:
                self.status.configure(text=f"Nie można otworzyć pliku: {exc}")
        self.save_photo.configure(state="normal" if self.jpeg else "disabled")
        self.save_csv.configure(state="normal" if self.values is not None else "disabled")
        self.draw_photo()
        self.draw_map()

    def draw_photo(self):
        c = self.photo_canvas
        c.delete("all")
        w, h = c.winfo_width(), c.winfo_height()
        if self.photo:
            ratio = min(max(1, w-20)/self.photo.width, max(1, h-20)/self.photo.height)
            size = (max(1, int(self.photo.width*ratio)), max(1, int(self.photo.height*ratio)))
            self.tk_photo = ImageTk.PhotoImage(self.photo.resize(size, Image.Resampling.LANCZOS))
            c.create_image(w/2, h/2, image=self.tk_photo)
        else:
            c.create_text(w/2, h/2, text="Brak zdjęcia", fill="#52616a")

    def draw_map(self):
        c = self.map_canvas
        c.delete("all")
        w, h = c.winfo_width(), c.winfo_height()
        if self.values is None:
            c.create_text(w/2, h/2, text="Brak mapy", fill="#52616a")
            return
        cell = max(1, min(w-60, h-60)/8)
        x0, y0 = (w-8*cell)/2+10, (h-8*cell)/2+10
        labels = [centimetres(v) for v in self.values]
        size = 13
        font = tkfont.Font(family="Segoe UI", size=size)
        while size > 6 and max(font.measure(label) for label in labels) > cell-6:
            size -= 1
            font.configure(size=size)
        self.map_font = font
        for i in range(8):
            c.create_text(x0+(i+.5)*cell, y0-16, text=str(i+1), fill="#52616a", font=("Segoe UI", 9))
            c.create_text(x0-18, y0+(i+.5)*cell, text=str(i+1), fill="#52616a", font=("Segoe UI", 9))
        for i, value in enumerate(self.values):
            x, y = x0+(i % 8)*cell, y0+(i // 8)*cell
            color, ink = cell_color(value)
            c.create_rectangle(x, y, x+cell, y+cell, fill=color, outline="white")
            c.create_text(x+cell/2, y+cell/2, text=labels[i], fill=ink, font=font)

    def export_photo(self):
        if self.jpeg:
            target = filedialog.asksaveasfilename(defaultextension=".jpg", filetypes=[("JPEG", "*.jpg")])
            if target:
                try:
                    Path(target).write_bytes(self.jpeg)
                    self.status.configure(text="Zapisano oryginalny JPEG bez ponownej kompresji.")
                except OSError as exc:
                    self.status.configure(text=f"Błąd zapisu: {exc}")

    def export_csv(self):
        if self.values is not None:
            target = filedialog.asksaveasfilename(defaultextension=".csv", filetypes=[("CSV", "*.csv")])
            if target:
                try:
                    with open(target, "w", newline="", encoding="utf-8") as stream:
                        csv.writer(stream).writerows([[centimetres(v) for v in self.values[i:i+8]] for i in range(0, 64, 8)])
                    self.status.configure(text="Zapisano macierz 8×8 w pełnych cm (separator: przecinek).")
                except OSError as exc:
                    self.status.configure(text=f"Błąd zapisu: {exc}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("paths", nargs="*", type=Path, help="JSON files or one folder")
    args = parser.parse_args()
    configure_display()
    root = tk.Tk()
    viewer = EventViewer(root)
    if len(args.paths) == 1 and args.paths[0].is_dir():
        viewer.folder = args.paths[0]
        viewer.set_paths(viewer.folder.glob("*.json"))
    else:
        viewer.set_paths(args.paths)
    root.mainloop()


if __name__ == "__main__":
    main()
