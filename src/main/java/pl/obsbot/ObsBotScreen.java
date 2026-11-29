package pl.obsbot;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;

public class ObsBotScreen extends Screen {
    private static final int W = 320;
    private static final int[] STACKS = {1, 3, 5, 9, 12, 18, 27, 36};
    private static final int[] WAIT = {1, 2, 3, 4, 5, 6, 8, 10};
    private static final int[] HP = {2, 4, 6, 8, 10, 12};

    private record Label(String text, int y) {}

    private int tab = 0;
    private int left, top, ph;
    private final List<Label> labels = new ArrayList<>();

    public ObsBotScreen() { super(Text.literal("ObsBot")); }

    @Override
    protected void init() {
        clearChildren();
        labels.clear();
        ObsBotConfig cfg = ObsBotMod.cfg;
        Bot bot = ObsBotMod.bot;

        left = (width - W) / 2;
        top = 10;
        int x = left + 10, w = W - 20, y = top + 28;

        addDrawableChild(ButtonWidget.builder(Text.literal(bot.isActive() ? "Stop" : "Start"), b -> {
            if (bot.isActive()) {
                bot.stop("Zatrzymano ręcznie");
                init();
            } else {
                bot.start();
                if (bot.isActive()) close(); else init();
            }
        }).dimensions(x, y, w, 24).build());

        y += 30;
        int half = (w - 6) / 2;
        addDrawableChild(ButtonWidget.builder(Text.literal("Wykryj portal"), b -> {
            BlockPos p = bot.detectPortal();
            if (p != null) bot.info("Portal: " + p.toShortString()); else bot.warn("Nie znaleziono portalu w pobliżu");
        }).dimensions(x, y, half, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Wyzeruj statystyki"), b -> bot.resetStats())
                .dimensions(x + half + 6, y, half, 20).build());

        y += 26;
        addDrawableChild(ButtonWidget.builder(Text.literal(tab == 0 ? "[ Ogólne ]" : "Ogólne"), b -> { tab = 0; init(); })
                .dimensions(x, y, half, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal(tab == 1 ? "[ Bezpieczeństwo ]" : "Bezpieczeństwo"), b -> { tab = 1; init(); })
                .dimensions(x + half + 6, y, half, 20).build());

        y += 28;
        int bx = left + W - 10 - 100;
        if (tab == 0) {
            labels.add(new Label("Podświetlanie", y));
            addDrawableChild(ButtonWidget.builder(Text.literal(cfg.highlight ? "WŁ" : "WYŁ"), b -> {
                cfg.highlight = !cfg.highlight; cfg.save(); b.setMessage(Text.literal(cfg.highlight ? "WŁ" : "WYŁ"));
            }).dimensions(bx, y - 4, 100, 20).build());

            y += 26;
            labels.add(new Label("Odkładanie do skrzynki", y));
            addDrawableChild(ButtonWidget.builder(Text.literal(cfg.depositStacks + " stacków"), b -> {
                cfg.depositStacks = next(STACKS, cfg.depositStacks); cfg.save(); b.setMessage(Text.literal(cfg.depositStacks + " stacków"));
            }).dimensions(bx, y - 4, 100, 20).build());

            y += 26;
            labels.add(new Label("Czekanie po /home", y));
            addDrawableChild(ButtonWidget.builder(Text.literal(cfg.homeWaitSec + " s"), b -> {
                cfg.homeWaitSec = next(WAIT, cfg.homeWaitSec); cfg.save(); b.setMessage(Text.literal(cfg.homeWaitSec + " s"));
            }).dimensions(bx, y - 4, 100, 20).build());
        } else {
            labels.add(new Label("Stop przy HP <=", y));
            addDrawableChild(ButtonWidget.builder(Text.literal(cfg.minHealth + " HP"), b -> {
                cfg.minHealth = next(HP, cfg.minHealth); cfg.save(); b.setMessage(Text.literal(cfg.minHealth + " HP"));
            }).dimensions(bx, y - 4, 100, 20).build());

            y += 26;
            labels.add(new Label("Stop przy lawie/dziurze", y));
            addDrawableChild(ButtonWidget.builder(Text.literal(cfg.lavaStop ? "WŁ" : "WYŁ"), b -> {
                cfg.lavaStop = !cfg.lavaStop; cfg.save(); b.setMessage(Text.literal(cfg.lavaStop ? "WŁ" : "WYŁ"));
            }).dimensions(bx, y - 4, 100, 20).build());
        }
        ph = (y + 20) + 78 - top;
    }

    private static int next(int[] opts, int cur) {
        for (int i = 0; i < opts.length; i++) if (opts[i] == cur) return opts[(i + 1) % opts.length];
        return opts[0];
    }

    @Override
    public void renderBackground(DrawContext ctx, int mx, int my, float delta) { /* bez rozmycia - widać grę */ }

    @Override
    public void render(DrawContext ctx, int mx, int my, float delta) {
        Bot bot = ObsBotMod.bot;
        ObsBotConfig cfg = ObsBotMod.cfg;
        ctx.fill(left, top, left + W, top + ph, 0xD0101010);

        ctx.drawTextWithShadow(textRenderer, "ObsBot", left + 10, top + 10, 0xFFFFFF);
        String st = bot.isActive() ? "Włączony" : "Wyłączony";
        ctx.drawTextWithShadow(textRenderer, st, left + W - 10 - textRenderer.getWidth(st), top + 10, bot.isActive() ? 0x55FF55 : 0xAAAAAA);

        for (Label l : labels) ctx.drawTextWithShadow(textRenderer, l.text(), left + 10, l.y(), 0xFFFFFF);

        super.render(ctx, mx, my, delta);

        int fy = top + ph - 70;
        ctx.fill(left + 10, fy - 6, left + W - 10, fy - 5, 0x60FFFFFF);
        if (!bot.msg.isEmpty()) ctx.drawTextWithShadow(textRenderer, bot.msg, left + 10, fy, bot.msgError ? 0xFF5555 : 0x55FF55);
        ctx.drawTextWithShadow(textRenderer, "Etap: " + bot.stage.label, left + 10, fy + 12, 0xAAAAAA);
        ctx.drawTextWithShadow(textRenderer, "Wykopano: " + bot.mined + "  ·  Cykle: " + bot.cycles, left + 10, fy + 24, 0xAAAAAA);
        String setup = "Pole: " + (cfg.pole1 != null && cfg.pole2 != null ? "OK" : "brak")
                + "  Skrz.: " + (cfg.chest != null ? "OK" : "brak")
                + "  Ender: " + (cfg.ender != null ? "OK" : "brak")
                + "  Portal: " + (cfg.portal != null ? "OK" : "auto");
        ctx.drawTextWithShadow(textRenderer, setup, left + 10, fy + 36, 0xAAAAAA);
        ctx.drawTextWithShadow(textRenderer, "F8 zamyka  ·  J awaryjny stop", left + 10, fy + 48, 0x777777);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == GLFW.GLFW_KEY_F8) { close(); return true; }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean shouldPause() { return false; }
}
