package pl.obsbot;

import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.VertexRendering;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

/** Podświetlanie pola, skrzyń, portalu i aktualnego celu. Jeśli to się nie kompiluje - usuń tę klasę i wywołanie Highlight.register(). */
public class Highlight {
    public static void register() {
        WorldRenderEvents.AFTER_ENTITIES.register(ctx -> {
            ObsBotConfig cfg = ObsBotMod.cfg;
            if (!cfg.highlight) return;
            MatrixStack m = ctx.matrixStack();
            VertexConsumerProvider vcp = ctx.consumers();
            if (m == null || vcp == null) return;
            Vec3d cam = ctx.camera().getPos();
            VertexConsumer vc = vcp.getBuffer(RenderLayer.getLines());

            BlockPos a = cfg.pole1Pos(), b = cfg.pole2Pos();
            if (a != null && b != null) {
                Box f = new Box(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()),
                        Math.max(a.getX(), b.getX()) + 1, Math.max(a.getY(), b.getY()) + 1, Math.max(a.getZ(), b.getZ()) + 1);
                draw(m, vc, f, cam, 0.2f, 1f, 0.2f);
            } else {
                if (a != null) draw(m, vc, new Box(a), cam, 0.2f, 1f, 0.2f);
                if (b != null) draw(m, vc, new Box(b), cam, 0.2f, 1f, 0.2f);
            }
            if (cfg.chestPos() != null) draw(m, vc, new Box(cfg.chestPos()), cam, 0.3f, 0.6f, 1f);
            if (cfg.enderPos() != null) draw(m, vc, new Box(cfg.enderPos()), cam, 0.7f, 0.3f, 1f);
            if (cfg.portalPos() != null) draw(m, vc, new Box(cfg.portalPos()), cam, 1f, 0.4f, 1f);
            if (ObsBotMod.bot.target != null) draw(m, vc, new Box(ObsBotMod.bot.target), cam, 1f, 0.2f, 0.2f);
        });
    }

    private static void draw(MatrixStack m, VertexConsumer vc, Box b, Vec3d cam, float r, float g, float bl) {
        VertexRendering.drawBox(m, vc, b.offset(-cam.x, -cam.y, -cam.z), r, g, bl, 1f);
    }
}
