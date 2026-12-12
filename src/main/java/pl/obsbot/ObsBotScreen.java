package pl.obsbot;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** GUI w stylu "pigułek": ciemny panel, zaokrąglone przyciski, przełączniki. Otwierane klawiszem F9. */
public class ObsBotScreen extends Screen {
    private static final int W = 360;
    private static final int[] STACKS = {1, 3, 5, 9, 12, 18, 27, 36};
    private static final int[] WAIT = {1, 2, 3, 4, 5, 6, 8, 10};
    private static final int[] HP = {2, 4, 6, 8, 10, 12};
    private static final int[] REPAIR_MIN = {1, 2, 5, 10, 15, 30};

    private static final int PANEL = 0xE0101214;
    private static final int PANEL_BORDER = 0xFF3A3D42;
    private static final int PILL = 0xFF25282C;
    private static final int PILL_HOVER = 0xFF30343A;
    private static final int PILL_BORDER = 0xFF5A5E64;
    private static final int WHITE = 0xFFFFFFFF;
    private static final int GRAY = 0xFF9A9EA5;
    private static final int DARK = 0xFF15171A;

    private static class Hit {
        final int x, y, w, h;
        final Runnable action;
        Hit(int x, int y, int w, int h, Runnable action) { this.x = x; this.y = y; this.w = w; this.h = h; this.action = action; }
        boolean in(double mx, double my) { return mx >= x && mx < x + w && my >= y && my < y + h; }
    }

    private record Row(String label, BooleanSupplier toggle, Supplier<String> value, Runnable action, int y) {}

    private int tab = 0;
    private int px, py, ph;
    private final List<Hit> hits = new ArrayList<>();
    private final List<Row> rows = new ArrayList<>();
    private Hit startHit, portalHit, resetHit, tab0Hit, tab1Hit;
    private int rowsEnd;

    public ObsBotScreen() { super(Text.literal("ObsBot")); }

    @Override
    protected void init() {
        hits.clear();
        rows.clear();
        ObsBotConfig cfg = ObsBotMod.cfg;
        Bot bot = ObsBotMod.bot;

        int nRows = tab == 0 ? 7 : 3;
        ph = 134 + nRows * 26 + 72;
        px = (width - W) / 2;
        py = Math.max(4, Math.min(24, (height - ph) / 2));
        int x = px + 14, w = W - 28;

        // Start / Stop
        startHit = new Hit(x, py + 38, w, 26, () -> {
            if (bot.isActive()) bot.stop("Zatrzymano ręcznie");
            else { bot.start(); if (bot.isActive()) close(); }
        });
        hits.add(startHit);

        // Wykryj portal / Wyzeruj statystyki
        int half = (w - 8) / 2;
        portalHit = new Hit(x, py + 72, half, 22, () -> {
            BlockPos p = bot.detectPortal();
            if (p != null) bot.info("Portal: " + p.toShortString()); else bot.warn("Nie znaleziono portalu w pobliżu");
        });
        resetHit = new Hit(x + half + 8, py + 72, half, 22, bot::resetStats);
        hits.add(portalHit);
        hits.add(resetHit);

        // Zakładki
        tab0Hit = new Hit(x, py + 102, half, 22, () -> { tab = 0; init(); });
        tab1Hit = new Hit(x + half + 8, py + 102, half, 22, () -> { tab = 1; init(); });
        hits.add(tab0Hit);
        hits.add(tab1Hit);

        int ry = py + 134;
        if (tab == 0) {
            addToggle("Podświetlanie", () -> cfg.highlight, () -> cfg.highlight = !cfg.highlight, ry); ry += 26;
            addToggle("Zbieranie obsydianu z podłogi", () -> cfg.collect, () -> cfg.collect = !cfg.collect, ry); ry += 26;
            addToggle("Auto-wykrywanie obsydianu", () -> cfg.autoDetect, () -> cfg.autoDetect = !cfg.autoDetect, ry); ry += 26;
            addCycle("Odkładanie do skrzynki", () -> cfg.depositStacks + " stacków", () -> cfg.depositStacks = next(STACKS, cfg.depositStacks), ry); ry += 26;
            addCycle("Czekanie po /home", () -> cfg.homeWaitSec + " s", () -> cfg.homeWaitSec = next(WAIT, cfg.homeWaitSec), ry); ry += 26;
            addToggle("Naprawiaj kilof (/repair)", () -> cfg.repair, () -> cfg.repair = !cfg.repair, ry); ry += 26;
            addCycle("Naprawiaj co", () -> cfg.repairMin + " min", () -> cfg.repairMin = next(REPAIR_MIN, cfg.repairMin), ry); ry += 26;
        } else {
            addCycle("Stop przy HP <=", () -> cfg.minHealth + " HP", () -> cfg.minHealth = next(HP, cfg.minHealth), ry); ry += 26;
            addToggle("Stop przy lawie/dziurze", () -> cfg.lavaStop, () -> cfg.lavaStop = !cfg.lavaStop, ry); ry += 26;
            addToggle("Chroń ramkę portalu", () -> cfg.protectFrame, () -> cfg.protectFrame = !cfg.protectFrame, ry); ry += 26;
        }
        rowsEnd = ry;
    }

    private void addToggle(String label, BooleanSupplier state, Runnable flip, int y) {
        Runnable act = () -> { flip.run(); ObsBotMod.cfg.save(); };
        rows.add(new Row(label, state, null, act, y));
        hits.add(new Hit(px + 14, y, W - 28, 22, act));
    }

    private void addCycle(String label, Supplier<String> value, Runnable step, int y) {
        Runnable act = () -> { step.run(); ObsBotMod.cfg.save(); };
        rows.add(new Row(label, null, value, act, y));
        hits.add(new Hit(px + 14, y, W - 28, 22, act));
    }

    private static int next(int[] opts, int cur) {
        for (int i = 0; i < opts.length; i++) if (opts[i] == cur) return opts[(i + 1) % opts.length];
        return opts[0];
    }

    // ---------- rysowanie ----------

    /** Prostokąt z "pikselowo" zaokrąglonymi rogami, bez nakładających się wypełnień. */
    private static void pill(DrawContext c, int x, int y, int w, int h, int color) {
        c.fill(x + 2, y, x + w - 2, y + 1, color);
        c.fill(x + 1, y + 1, x + w - 1, y + 2, color);
        c.fill(x, y + 2, x + w, y + h - 2, color);
        c.fill(x + 1, y + h - 2, x + w - 1, y + h - 1, color);
        c.fill(x + 2, y + h - 1, x + w - 2, y + h, color);
    }

    private static void pill(DrawContext c, int x, int y, int w, int h, int fill, int border) {
        pill(c, x, y, w, h, border);
        pill(c, x + 1, y + 1, w - 2, h - 2, fill);
    }

    private void centerText(DrawContext c, String s, int x, int y, int w, int h, int color) {
        c.drawText(textRenderer, s, x + (w - textRenderer.getWidth(s)) / 2, y + (h - 8) / 2 + 1, color, false);
    }

    private void button(DrawContext c, Hit hit, String text, int mx, int my) {
        boolean hov = hit.in(mx, my);
        pill(c, hit.x, hit.y, hit.w, hit.h, hov ? PILL_HOVER : PILL, PILL_BORDER);
        centerText(c, text, hit.x, hit.y, hit.w, hit.h, WHITE);
    }

    @Override
    public void renderBackground(DrawContext ctx, int mx, int my, float delta) { /* bez rozmycia - widać grę */ }

    @Override
    public void render(DrawContext ctx, int mx, int my, float delta) {
        Bot bot = ObsBotMod.bot;
        ObsBotConfig cfg = ObsBotMod.cfg;
        int x = px + 14, w = W - 28;

        // panel
        pill(ctx, px, py, W, ph, PANEL_BORDER);
        pill(ctx, px + 1, py + 1, W - 2, ph - 2, PANEL);

        // nagłówek
        ctx.drawText(textRenderer, "ObsBot", x, py + 12, WHITE, true);
        String st = bot.isActive() ? "Włączony" : "Wyłączony";
        int stW = textRenderer.getWidth(st) + 28;
        int sx = px + W - 14 - stW;
        pill(ctx, sx, py + 6, stW, 20, PILL, PILL_BORDER);
        ctx.fill(sx + 9, py + 13, sx + 15, py + 19, bot.isActive() ? 0xFF55FF55 : 0xFF888C92);
        ctx.drawText(textRenderer, st, sx + 20, py + 12, WHITE, false);
        ctx.fill(x, py + 31, x + w, py + 32, 0x40FFFFFF);

        // Start / Stop (jasny, jak na wzorze)
        boolean sh = startHit.in(mx, my);
        if (bot.isActive()) {
            pill(ctx, startHit.x, startHit.y, startHit.w, startHit.h, sh ? 0xFFFF7070 : 0xFFE05555);
            centerText(ctx, "Stop", startHit.x, startHit.y, startHit.w, startHit.h, WHITE);
        } else {
            pill(ctx, startHit.x, startHit.y, startHit.w, startHit.h, sh ? 0xFFFFFFFF : 0xFFE8E8E8);
            centerText(ctx, "Start", startHit.x, startHit.y, startHit.w, startHit.h, DARK);
        }

        button(ctx, portalHit, "Wykryj portal", mx, my);
        button(ctx, resetHit, "Wyzeruj statystyki", mx, my);

        // zakładki
        pill(ctx, x, py + 102, w, 22, 0xFF1B1D20);
        drawTab(ctx, tab0Hit, "Ogólne", tab == 0, mx, my);
        drawTab(ctx, tab1Hit, "Bezpieczeństwo", tab == 1, mx, my);

        // wiersze ustawień
        for (Row r : rows) {
            boolean hov = mx >= x && mx < x + w && my >= r.y() && my < r.y() + 22;
            if (hov) pill(ctx, x, r.y(), w, 22, 0x30FFFFFF);
            ctx.drawText(textRenderer, r.label(), x + 8, r.y() + 7, WHITE, true);
            if (r.toggle() != null) {
                drawSwitch(ctx, x + w - 8 - 34, r.y() + 3, r.toggle().getAsBoolean());
            } else {
                String v = r.value().get();
                int vw = Math.max(52, textRenderer.getWidth(v) + 20);
                int vx = x + w - 8 - vw;
                pill(ctx, vx, r.y() + 2, vw, 18, hov ? PILL_HOVER : PILL, PILL_BORDER);
                centerText(ctx, v, vx, r.y() + 2, vw, 18, WHITE);
            }
        }

        // stopka
        int fy = rowsEnd + 2;
        ctx.fill(x, fy, x + w, fy + 1, 0x40FFFFFF);
        if (!bot.msg.isEmpty()) ctx.drawText(textRenderer, textRenderer.trimToWidth(bot.msg, w), x, fy + 9, bot.msgError ? 0xFFFF5555 : 0xFF55FF55, true);
        ctx.drawText(textRenderer, "Etap: " + bot.stage.label, x, fy + 21, GRAY, true);
        ctx.drawText(textRenderer, "Wykopano: " + bot.mined + "  ·  Cykle: " + bot.cycles, x, fy + 33, GRAY, true);
        String setup = "Pole: " + ok(cfg.pole1 != null && cfg.pole2 != null)
                + "  Skrz.: " + ok(cfg.chest != null)
                + "  Ender: " + ok(cfg.ender != null)
                + "  Portal: " + (cfg.portal != null ? "OK" : "auto");
        ctx.drawText(textRenderer, setup, x, fy + 45, GRAY, true);
        ctx.drawText(textRenderer, "F9 zamyka  ·  J awaryjny stop", x, fy + 57, 0xFF6A6E75, true);
    }

    private static String ok(boolean b) { return b ? "OK" : "brak"; }

    private void drawTab(DrawContext c, Hit h, String text, boolean active, int mx, int my) {
        if (active) {
            pill(c, h.x + 2, h.y + 2, h.w - 4, h.h - 4, 0xFF4A4E55, PILL_BORDER);
            centerText(c, text, h.x, h.y, h.w, h.h, WHITE);
        } else {
            centerText(c, text, h.x, h.y, h.w, h.h, h.in(mx, my) ? WHITE : 0xFF80848B);
        }
    }

    private void drawSwitch(DrawContext c, int x, int y, boolean on) {
        if (on) {
            pill(c, x, y, 34, 16, 0xFFE8E8E8, 0xFFFFFFFF);
            pill(c, x + 21, y + 3, 10, 10, 0xFF15171A);
        } else {
            pill(c, x, y, 34, 16, 0xFF25282C, PILL_BORDER);
            pill(c, x + 3, y + 3, 10, 10, 0xFFE8E8E8);
        }
    }

    // ---------- sterowanie ----------

    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        if (button == 0) {
            for (Hit h : hits) {
                if (h.in(mx, my)) {
                    client.getSoundManager().play(PositionedSoundInstance.master(SoundEvents.UI_BUTTON_CLICK, 1.0F));
                    h.action.run();
                    return true;
                }
            }
        }
        return super.mouseClicked(mx, my, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == GLFW.GLFW_KEY_F9) { close(); return true; }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean shouldPause() { return false; }
}
