package pl.obsbot;

import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.DeathScreen;
import net.minecraft.client.gui.screen.GameMenuScreen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.state.property.Properties;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkStatus;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Kolejność kopania w polu: najpierw 2. warstwa od dołu (Y+1), potem wyżej, najniższa warstwa na końcu;
 * bot nigdy nie kopie bloku pod własnymi stopami.
 * Cykl: /home (Domek #1) -> [enderchest: kilof] -> [skrzynka: obsydian] -> portal -> nether -> kopanie -> zbieranie -> /home -> ...
 * Błędy nie wyłączają bota: robi ponowienie cyklu (max 8 błędów pod rząd). Zatrzymuje się tylko przy twardych problemach
 * (brak kilofa, pełna skrzynka, rozłączenie, ręczny stop).
 */
public class Bot {
    public enum Stage {
        OFF("Wyłączony"), HOME_SEND("Wysyłam /home"), HOME_MENU("Menu /home"), HOME_WAIT("Czekam po /home"),
        HOME_DECIDE("Sprawdzam stan"), WALK_ENDER("Idę do enderchesta"), ENDER("Enderchest"),
        WALK_CHEST("Idę do skrzynki"), CHEST("Odkładam obsydian"), TO_PORTAL("Idę do portalu"),
        PORTAL_WAIT("Czekam w portalu"), NETHER_WAIT("Nether - ładowanie"),
        COLLECT("Zbieram obsydian z podłogi"), MINE("Kopię obsydian"), RECOVER("Ponawiam po błędzie");

        public final String label;
        Stage(String l) { label = l; }
    }

    private static final Pattern HOME_NAME = Pattern.compile("Domek #1(?!\\d)");
    private static final double REACH = 4.4;
    private static final int MAX_FAILS = 8;

    private final ObsBotConfig cfg;
    private final MinecraftClient mc = MinecraftClient.getInstance();

    public Stage stage = Stage.OFF;
    public String msg = "";
    public boolean msgError;
    public int mined, cycles;
    public BlockPos target;

    private int ticks, sub, retries, mineTicks, walkTicks, lastClick, scanWait;
    private int failCount, nullTicks, deadTicks;
    private boolean enderTried, chestTried, walking, deadFlag;
    private final Set<BlockPos> skip = new HashSet<>();
    private final Set<Integer> tried = new HashSet<>();
    private final Set<Integer> ignoredItems = new HashSet<>();
    private int repairTicks, repairWait, collectId = -1, collectTicks;
    private boolean lowRepairTried;
    private Integer autoBaseY;
    private record PBlock(BlockPos pos, Direction.Axis axis) {}
    private final List<PBlock> portalBlocks = new ArrayList<>();
    private int obsSeen, frameSeen, underSeen, portalOutTicks;
    private final List<BlockPos> path = new ArrayList<>();
    private int pathIdx, pathAge;
    private BlockPos pathFor;

    public Bot(ObsBotConfig cfg) { this.cfg = cfg; }

    public boolean isActive() { return stage != Stage.OFF; }

    public void resetStats() { mined = 0; cycles = 0; }

    // ---------- start / stop ----------

    public void start() {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) return;
        if (!goodPick(p.getInventory().getStack(0))) {
            warn("Włóż diamentowy lub netherytowy kilof do slotu 1!");
            return;
        }
        if (!pickOk(p.getInventory().getStack(0))) {
            warn("Kilof w slocie 1 ma <= 50 użyć!");
            return;
        }
        if ((cfg.pole1Pos() == null || cfg.pole2Pos() == null) && !cfg.autoDetect) {
            warn("Ustaw pole komendami /pole-1 i /pole-2 (albo włącz auto-wykrywanie)");
            return;
        }
        p.getInventory().selectedSlot = 0;
        retries = 0;
        failCount = 0;
        nullTicks = 0;
        deadFlag = false;
        enderTried = chestTried = false;
        repairTicks = 0;
        repairWait = 0;
        lowRepairTried = false;
        ignoredItems.clear();
        target = null;
        skip.clear();
        autoBaseY = null;
        pathFor = null;
        info("Start");
        if (inNether()) { scanWait = 0; refreshPortalBlocks(); portalOutTicks = 0; go(Stage.MINE); } else go(Stage.HOME_SEND);
    }

    public void stop(String why) {
        stage = Stage.OFF;
        target = null;
        release();
        warn(why);
        if (mc.player != null) {
            mc.player.sendMessage(Text.literal("[ObsBot] " + why).formatted(Formatting.RED), false);
        }
    }

    public void info(String s) { msg = s; msgError = false; }
    public void warn(String s) { msg = s; msgError = true; }

    /** Błąd niekrytyczny: nie wyłączaj bota, odczekaj chwilę i zacznij cykl od /home. */
    private void fail(String why) {
        release();
        target = null;
        retries = 0;
        if (mc.player != null && mc.currentScreen instanceof GenericContainerScreen) mc.player.closeHandledScreen();
        if (++failCount > MAX_FAILS) { stop("Za dużo błędów pod rząd: " + why); return; }
        warn(why + " - ponawiam (" + failCount + "/" + MAX_FAILS + ")");
        go(Stage.RECOVER);
    }

    // ---------- main tick ----------

    public void tick() {
        if (stage == Stage.OFF) return;
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null || mc.interactionManager == null) {
            release();
            if (++nullTicks > 20 * 30) stop("Rozłączono ze światem");
            return;
        }
        nullTicks = 0;
        if (mc.currentScreen instanceof ObsBotScreen) { release(); return; }

        // śmierć: odrodź się i zacznij od /home
        if (mc.currentScreen instanceof DeathScreen || !p.isAlive()) {
            deadFlag = true;
            release();
            if (deadTicks++ % 40 == 0) p.requestRespawn();
            return;
        }
        if (deadFlag) {
            deadFlag = false;
            deadTicks = 0;
            info("Odrodzono się - wracam /home");
            go(Stage.RECOVER);
            return;
        }
        // menu pauzy po utracie fokusu okna nie może zatrzymać bota
        if (mc.currentScreen instanceof GameMenuScreen && !mc.isWindowFocused()) mc.setScreen(null);

        // niskie HP: wracaj do domu / czekaj na regenerację zamiast się wyłączać
        if (p.getHealth() + p.getAbsorptionAmount() <= cfg.minHealth) {
            boolean homeStage = stage == Stage.HOME_SEND || stage == Stage.HOME_MENU || stage == Stage.HOME_WAIT
                    || stage == Stage.HOME_DECIDE || stage == Stage.RECOVER;
            if (!homeStage) {
                if (inNether()) { goHome("Niskie HP - wracam /home"); return; }
                info("Niskie HP - czekam na regenerację");
                release();
                return;
            }
        }

        ticks++;
        repairTicks++;
        walking = false;

        switch (stage) {
            case RECOVER -> recover(p);
            case HOME_SEND -> homeSend(p);
            case HOME_MENU -> homeMenu(p);
            case HOME_WAIT -> homeWait(p);
            case HOME_DECIDE -> homeDecide(p);
            case WALK_ENDER -> walkToBlock(cfg.enderPos(), Stage.ENDER);
            case WALK_CHEST -> walkToBlock(cfg.chestPos(), Stage.CHEST);
            case ENDER -> enderStage(p);
            case CHEST -> chestStage(p);
            case TO_PORTAL -> toPortal(p);
            case PORTAL_WAIT -> portalWait(p);
            case NETHER_WAIT -> netherWait(p);
            case COLLECT -> collect(p);
            case MINE -> mine(p);
            default -> { }
        }
        if (!walking) release();
    }

    private void go(Stage s) { stage = s; ticks = 0; sub = 0; }

    private void goHome(String why) {
        info(why);
        lowRepairTried = false;
        enderTried = false;
        chestTried = false;
        target = null;
        go(Stage.HOME_SEND);
    }

    private void recover(ClientPlayerEntity p) {
        if (mc.currentScreen != null && !(mc.currentScreen instanceof DeathScreen)) p.closeHandledScreen();
        if (ticks >= 100) goHome("Ponawiam cykl od /home");
    }

    // ---------- /home ----------

    private void homeSend(ClientPlayerEntity p) {
        if (ticks == 1 && mc.currentScreen != null) p.closeHandledScreen();
        if (ticks >= 4) {
            p.networkHandler.sendChatCommand("home");
            go(Stage.HOME_MENU);
        }
    }

    private void homeMenu(ClientPlayerEntity p) {
        if (mc.currentScreen instanceof GenericContainerScreen gcs) {
            if (++sub < 6) return; // poczekaj aż itemy się załadują
            GenericContainerScreenHandler h = gcs.getScreenHandler();
            int size = h.getRows() * 9;
            for (Slot s : h.slots) {
                if (s.id >= size) break;
                ItemStack st = s.getStack();
                if (st.isEmpty()) continue;
                if (HOME_NAME.matcher(st.getName().getString()).find()) {
                    mc.interactionManager.clickSlot(h.syncId, s.id, 0, SlotActionType.PICKUP, p); // LPM = teleport
                    retries = 0;
                    info("Teleport do Domek #1");
                    go(Stage.HOME_WAIT);
                    return;
                }
            }
            if (sub > 40) fail("Nie znaleziono 'Domek #1' w menu /home");
        } else if (ticks > 80) {
            if (++retries > 3) fail("Menu /home się nie otwiera");
            else go(Stage.HOME_SEND);
        }
    }

    private void homeWait(ClientPlayerEntity p) {
        if (ticks >= Math.max(1, cfg.homeWaitSec) * 20) {
            if (mc.currentScreen != null) p.closeHandledScreen();
            go(Stage.HOME_DECIDE);
        }
    }

    private void homeDecide(ClientPlayerEntity p) {
        if (repairWait > 0) { repairWait--; return; }
        if (inNether()) { // teleport nie zadziałał
            if (++retries > 3) fail("/home nie przeniósł z Nethera");
            else go(Stage.HOME_SEND);
            return;
        }
        retries = 0;
        if (cfg.repair && repairTicks >= cfg.repairMin * 1200) { sendRepair(p); repairWait = 20; return; }
        if (!pickOk(p.getInventory().getStack(0))) {
            if (cfg.repair && !lowRepairTried) { lowRepairTried = true; sendRepair(p); repairWait = 30; return; }
            if (cfg.enderPos() == null) { stop("Kilof <= 50 użyć - ustaw enderchest (/enderchest)"); return; }
            if (enderTried) { stop("Brak kilofa z >50 użyciami (enderchest)"); return; }
            enderTried = true;
            go(Stage.WALK_ENDER);
            return;
        }
        if (needDeposit(p) && !chestTried) {
            if (cfg.chestPos() == null) { stop("Ustaw skrzynkę komendą /skrzynka-na-obs"); return; }
            chestTried = true;
            go(Stage.WALK_CHEST);
            return;
        }
        go(Stage.TO_PORTAL);
    }

    // ---------- skrzynki ----------

    private void walkToBlock(BlockPos pos, Stage next) {
        ClientPlayerEntity p = mc.player;
        if (pos == null) { stop("Nie ustawiono skrzyni"); return; }
        Vec3d c = Vec3d.ofCenter(pos);
        if (p.getEyePos().distanceTo(c) <= 3.8) { tried.clear(); go(next); lastClick = 0; return; }
        if (ticks > 400) { fail("Nie mogę dojść do skrzyni"); return; }
        if (!walkTo(c)) fail("Lawa/dziura przed botem");
    }

    /** true gdy kontener jest otwarty i zsynchronizowany */
    private boolean containerReady(BlockPos pos) {
        ClientPlayerEntity p = mc.player;
        if (!(mc.currentScreen instanceof GenericContainerScreen)) {
            if (ticks == 1 || ticks % 40 == 0) {
                Vec3d c = Vec3d.ofCenter(pos);
                lookAt(c);
                mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, new BlockHitResult(c, Direction.UP, pos, false));
            }
            if (ticks > 200) fail("Nie mogę otworzyć skrzyni");
            return false;
        }
        return ++sub > 8;
    }

    private void enderStage(ClientPlayerEntity p) {
        BlockPos pos = cfg.enderPos();
        if (pos == null) { stop("Nie ustawiono enderchesta"); return; }
        if (!containerReady(pos)) return;
        GenericContainerScreenHandler h = ((GenericContainerScreen) mc.currentScreen).getScreenHandler();
        if (sub == 9) {
            int chestSize = h.getRows() * 9;
            int hotbar0 = h.slots.size() - 9; // slot 1 paska
            int repl = -1;
            for (int i = 0; i < chestSize; i++) {
                if (pickOk(h.slots.get(i).getStack())) { repl = i; break; }
            }
            if (repl >= 0) {
                // SWAP z hotbarem 0: stary kilof ląduje w tym slocie enderchesta, nowy w slocie 1
                mc.interactionManager.clickSlot(h.syncId, repl, 0, SlotActionType.SWAP, p);
                info("Wymieniono kilof z enderchesta");
            } else if (!h.slots.get(hotbar0).getStack().isEmpty()) {
                // shift-klik = pierwszy wolny slot enderchesta
                mc.interactionManager.clickSlot(h.syncId, hotbar0, 0, SlotActionType.QUICK_MOVE, p);
                info("Kilof odłożony do enderchesta");
            }
        } else if (sub > 20) {
            p.closeHandledScreen();
            go(Stage.HOME_DECIDE);
        }
    }

    private void chestStage(ClientPlayerEntity p) {
        BlockPos pos = cfg.chestPos();
        if (pos == null) { stop("Nie ustawiono skrzynki"); return; }
        if (!containerReady(pos)) return;
        GenericContainerScreenHandler h = ((GenericContainerScreen) mc.currentScreen).getScreenHandler();
        int chestSize = h.getRows() * 9;
        Slot next = null;
        for (Slot s : h.slots) {
            if (s.id < chestSize) continue;
            if (s.getStack().isOf(Items.OBSIDIAN) && !tried.contains(s.id)) { next = s; break; }
        }
        if (next != null) {
            if (sub % 2 == 1) {
                mc.interactionManager.clickSlot(h.syncId, next.id, 0, SlotActionType.QUICK_MOVE, p);
                tried.add(next.id);
                lastClick = sub;
            }
        } else if (sub - lastClick > 8) {
            p.closeHandledScreen();
            if (needDeposit(p)) stop("Skrzynka na obsydian jest pełna");
            else go(Stage.HOME_DECIDE);
        }
    }

    // ---------- portal ----------

    private void toPortal(ClientPlayerEntity p) {
        if (inNether()) { go(Stage.NETHER_WAIT); return; }
        BlockPos portal = cfg.portalPos();
        if (portal == null || !mc.world.getBlockState(portal).isOf(Blocks.NETHER_PORTAL)) {
            portal = detectPortal();
            if (portal == null) { fail("Nie wykryto portalu w pobliżu domku"); return; }
        }
        if (inPortal(p)) { go(Stage.PORTAL_WAIT); return; }
        if (ticks > 600) { fail("Nie mogę dojść do portalu"); return; }
        if (!walkTo(Vec3d.ofBottomCenter(portal))) fail("Lawa/dziura przed botem");
    }

    private void portalWait(ClientPlayerEntity p) {
        if (inNether()) { go(Stage.NETHER_WAIT); return; }
        if (!inPortal(p)) { go(Stage.TO_PORTAL); return; }
        if (ticks > 400) fail("Portal nie przeniósł do Nethera");
    }

    /** Po przejściu portalem: poczekaj aż załadują się chunki i zacznij szukać obsydianu. */
    private void netherWait(ClientPlayerEntity p) {
        if (!inNether()) { go(Stage.TO_PORTAL); return; }
        boolean loaded = chunkLoaded(p.getBlockPos().getX() >> 4, p.getBlockPos().getZ() >> 4);
        if ((ticks >= 40 && loaded) || ticks > 300) {
            cycles++;
            failCount = 0;
            skip.clear();
            autoBaseY = null;
            target = null;
            scanWait = 0;
            mineTicks = walkTicks = 0;
            refreshPortalBlocks();
            portalOutTicks = 0;
            info("W Netherze - szukam obsydianu");
            go(Stage.MINE);
        }
    }

    /** Szuka najbliższego bloku portalu wokół gracza i zapisuje go. */
    public BlockPos detectPortal() {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) return null;
        BlockPos c = p.getBlockPos();
        BlockPos best = null;
        double bd = Double.MAX_VALUE;
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (int dx = -24; dx <= 24; dx++)
            for (int dy = -10; dy <= 10; dy++)
                for (int dz = -24; dz <= 24; dz++) {
                    m.set(c.getX() + dx, c.getY() + dy, c.getZ() + dz);
                    if (!mc.world.getBlockState(m).isOf(Blocks.NETHER_PORTAL)) continue;
                    double d = m.getSquaredDistance(c);
                    if (d < bd) { bd = d; best = m.toImmutable(); }
                }
        if (best != null) {
            cfg.portal = ObsBotConfig.arr(best);
            cfg.save();
        }
        return best;
    }

    // ---------- kopanie ----------

    private void mine(ClientPlayerEntity p) {
        if (!inNether()) {
            if (ticks > 200) goHome("Nie jestem w Netherze - wracam");
            return;
        }
        if (repairWait > 0) { repairWait--; return; }
        if (portalBlocks.isEmpty() && ticks % 20 == 1) refreshPortalBlocks();
        if (leavePortal(p)) return; // stoisz w portalu = po kilku sekundach wróci do Overworldu
        p.getInventory().selectedSlot = 0;
        if (cfg.repair && repairTicks >= cfg.repairMin * 1200) { sendRepair(p); repairWait = 10; return; }
        if (pickOk(p.getInventory().getStack(0))) {
            lowRepairTried = false;
        } else {
            if (cfg.repair && !lowRepairTried) { lowRepairTried = true; sendRepair(p); repairWait = 30; return; }
            finishTrip("Kilof <= 50 użyć - odkładam");
            return;
        }
        if (needDeposit(p)) { finishTrip("Ekwipunek pełny - odkładam obsydian"); return; }
        if (emptySlots(p) == 0) { stop("Pełny ekwipunek (bez obsydianu)"); return; }

        if (target != null && !mc.world.getBlockState(target).isOf(Blocks.OBSIDIAN)) {
            mined++;
            failCount = 0;
            target = null;
            scanWait = 0;
        }
        if (target != null && underFeet(p, target)) { skip.add(target); target = null; } // stanął na celu - nie kop pod sobą
        if (target == null) {
            if (scanWait > 0) { scanWait--; approachField(p); return; }
            target = pickTarget(p);
            mineTicks = walkTicks = 0;
            if (stage == Stage.OFF) return;
            if (target == null) {
                scanWait = 10;
                if (ticks < 60) return;                              // chwila na załadowanie świata po portalu
                if (!fieldLoaded() && ticks < 20 * 60) { approachField(p); return; } // pole jeszcze niezaładowane - idź w jego stronę
                finishTrip("Brak celu - wracam /home (obsydian: " + obsSeen + ", ramka: " + frameSeen + ", pod nogami: " + underSeen + ", pominięte: " + skip.size() + ")");
                return;
            }
            info("Cel: obsydian " + target.toShortString());
        }

        BlockHitResult hit = rayTo(p, target);
        if (hit == null) {
            // cel zasłonięty innym obsydianem - kop zasłaniający blok zamiast pchać się w ścianę
            BlockPos bl = blocker(p, target);
            if (bl != null) { target = bl; mineTicks = walkTicks = 0; hit = rayTo(p, target); }
        }
        if (hit != null && p.getEyePos().distanceTo(hit.getPos()) <= REACH) {
            lookAt(hit.getPos());
            mc.interactionManager.updateBlockBreakingProgress(target, hit.getSide());
            p.swingHand(Hand.MAIN_HAND);
            if (++mineTicks > 20 * 45) { skip.add(target); target = null; }
        } else {
            info("Idę do " + target.toShortString() + " (odl. " + Math.round(p.getEyePos().distanceTo(Vec3d.ofCenter(target))) + ")");
            if (!followPath(p, target)) { skip.add(target); target = null; pathFor = null; return; } // brak drogi / lawa - pomiń ten blok
            if (++walkTicks > 20 * 25) { skip.add(target); target = null; pathFor = null; }
        }
    }

    // ---------- wyszukiwanie ścieżki (A*) ----------

    private boolean freeCell(BlockPos pos) {
        var st = mc.world.getBlockState(pos);
        if (!st.getCollisionShape(mc.world, pos).isEmpty()) return false;
        if (st.isOf(Blocks.NETHER_PORTAL) || st.isOf(Blocks.FIRE) || st.isOf(Blocks.SOUL_FIRE)) return false;
        return !st.getFluidState().isIn(FluidTags.LAVA);
    }

    private boolean standable(BlockPos c) {
        BlockPos d = c.down();
        if (mc.world.getBlockState(d).getCollisionShape(mc.world, d).isEmpty()) return false;
        if (mc.world.getBlockState(d).isOf(Blocks.MAGMA_BLOCK)) return false;
        return freeCell(c) && freeCell(c.up());
    }

    /** Czy ze stanowiska c da się wykopać blok t (zasięg + brak przeszkody innej niż mineralny obsydian). */
    private boolean goalOk(ClientPlayerEntity p, BlockPos c, BlockPos t) {
        if (t.getX() == c.getX() && t.getZ() == c.getZ() && t.getY() == c.getY() - 1) return false; // pod stopami
        Vec3d eye = new Vec3d(c.getX() + 0.5, c.getY() + 1.62, c.getZ() + 0.5);
        Vec3d tc = Vec3d.ofCenter(t);
        if (eye.distanceTo(tc) > 3.9) return false;
        BlockHitResult r = mc.world.raycast(new RaycastContext(eye, tc,
                RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, p));
        if (r.getType() != HitResult.Type.BLOCK) return false;
        BlockPos b = r.getBlockPos();
        return b.equals(t) || (mc.world.getBlockState(b).isOf(Blocks.OBSIDIAN) && !skip.contains(b) && !isPortalFrame(b));
    }

    private record PNode(BlockPos pos, double f) {}

    /** A* po blokach, na których można stanąć (chodzenie, wskakiwanie o 1, schodzenie o max 2). Zwraca stanowiska bez startu. */
    private List<BlockPos> findPath(ClientPlayerEntity p, BlockPos t) {
        BlockPos start = p.getBlockPos();
        Vec3d tc = Vec3d.ofCenter(t);
        Direction[] hd = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
        int[] dys = {0, 1, -1, -2};
        PriorityQueue<PNode> open = new PriorityQueue<>((x, y) -> Double.compare(x.f(), y.f()));
        Map<Long, Double> g = new HashMap<>();
        Map<Long, BlockPos> parent = new HashMap<>();
        Set<Long> closed = new HashSet<>();
        g.put(start.asLong(), 0.0);
        open.add(new PNode(start, 0));
        int expansions = 0;
        while (!open.isEmpty() && expansions++ < 5000) {
            BlockPos cur = open.poll().pos();
            if (!closed.add(cur.asLong())) continue;
            if (!cur.equals(start) && goalOk(p, cur, t)) {
                List<BlockPos> out = new ArrayList<>();
                BlockPos n = cur;
                while (n != null && !n.equals(start)) { out.add(n); n = parent.get(n.asLong()); }
                Collections.reverse(out);
                return out;
            }
            double gc = g.get(cur.asLong());
            for (Direction d : hd) {
                BlockPos n = cur.offset(d);
                for (int dy : dys) {
                    BlockPos c = n.up(dy);
                    if (Math.abs(c.getX() - start.getX()) > 48 || Math.abs(c.getZ() - start.getZ()) > 48) break;
                    if (!standable(c)) continue;
                    if (dy == 1 && !(freeCell(cur.up(2)))) continue;
                    if (dy < 0 && !(freeCell(n) && freeCell(n.up()))) continue;
                    double ng = gc + 1 + (dy != 0 ? 0.5 : 0);
                    Double old = g.get(c.asLong());
                    if (old != null && old <= ng) break;
                    g.put(c.asLong(), ng);
                    parent.put(c.asLong(), cur);
                    double h = Math.max(0, Vec3d.ofBottomCenter(c).distanceTo(tc) - 4.0);
                    open.add(new PNode(c, ng + h));
                    break;
                }
            }
        }
        return null;
    }

    /** Idzie do stanowiska, z którego da się kopać cel. false = nie ma bezpiecznej drogi. */
    private boolean followPath(ClientPlayerEntity p, BlockPos t) {
        if (pathFor == null || !pathFor.equals(t) || ++pathAge > 40) {
            pathAge = 0;
            List<BlockPos> np = findPath(p, t);
            if (np == null) {
                pathFor = null;
                // cel daleko (np. pole niezaładowane / inny koniec mapy) - idź prosto w jego stronę
                double dx = t.getX() + 0.5 - p.getX(), dz = t.getZ() + 0.5 - p.getZ();
                if (Math.hypot(dx, dz) > 40) return walkTo(Vec3d.ofCenter(t));
                return false;
            }
            pathFor = t;
            path.clear();
            path.addAll(np);
            pathIdx = 0;
        }
        while (pathIdx < path.size()) {
            BlockPos n = path.get(pathIdx);
            double dx = p.getX() - (n.getX() + 0.5), dz = p.getZ() - (n.getZ() + 0.5);
            if (Math.abs(p.getY() - n.getY()) < 1.2 && dx * dx + dz * dz < 0.12) pathIdx++; else break;
        }
        if (pathIdx >= path.size()) return true; // na miejscu - kopanie przejmie w następnym ticku
        return walkTo(Vec3d.ofBottomCenter(path.get(pathIdx)));
    }

    /** Pole z /pole-1 i /pole-2 ma pierwszeństwo; gdy puste lub niezaładowane, szuka obsydianu wokół siebie. */
    private BlockPos pickTarget(ClientPlayerEntity p) {
        obsSeen = frameSeen = underSeen = 0;
        BlockPos a = cfg.pole1Pos(), b = cfg.pole2Pos();
        Vec3d eye = p.getEyePos();
        BlockPos bestVis = null, bestAny = null;
        double dv = Double.MAX_VALUE, da = Double.MAX_VALUE;
        BlockPos.Mutable m = new BlockPos.Mutable();

        if (a != null && b != null) {
            int x1 = Math.min(a.getX(), b.getX()), x2 = Math.max(a.getX(), b.getX());
            int y1 = Math.min(a.getY(), b.getY()), y2 = Math.max(a.getY(), b.getY());
            int z1 = Math.min(a.getZ(), b.getZ()), z2 = Math.max(a.getZ(), b.getZ());
            long vol = (long) (x2 - x1 + 1) * (y2 - y1 + 1) * (z2 - z1 + 1);
            if (vol > 300_000) { stop("Pole za duże (>300 000 bloków)"); return null; }
            // Kolejność warstw (oś Y): najpierw 2. od dołu (y1+1), potem wyżej, a najniższa (y1) na samym końcu.
            // Dzięki temu bot stoi na dolnej warstwie i nie wpada w dziurę / lawę pod polem.
            int height = y2 - y1 + 1;
            for (int i = 0; i < height && bestAny == null; i++) {
                int y = (i < height - 1) ? y1 + 1 + i : y1;
                for (int x = x1; x <= x2; x++)
                    for (int z = z1; z <= z2; z++) {
                        m.set(x, y, z);
                        if (!mc.world.getBlockState(m).isOf(Blocks.OBSIDIAN)) continue;
                        obsSeen++;
                        if (skip.contains(m)) continue;
                        if (isPortalFrame(m)) { frameSeen++; continue; }
                        if (underFeet(p, m)) { underSeen++; continue; }
                        double d = eye.squaredDistanceTo(Vec3d.ofCenter(m));
                        if (d < da) { da = d; bestAny = m.toImmutable(); }
                        if (d < REACH * REACH && d < dv && rayTo(p, m) != null) { dv = d; bestVis = m.toImmutable(); }
                    }
            }
        }
        BlockPos r = bestVis != null ? bestVis : bestAny;
        if (r == null && cfg.autoDetect) r = autoTarget(p);
        return r;
    }

    /** Samodzielne wykrywanie obsydianu w promieniu 16 bloków (bez ramek portali). Też w kolejności Y:
     *  najpierw 2. warstwa od dołu, potem wyżej, najniższa na końcu (dół ustalany raz na kurs). */
    private BlockPos autoTarget(ClientPlayerEntity p) {
        BlockPos c = p.getBlockPos();
        BlockPos.Mutable m = new BlockPos.Mutable();
        if (autoBaseY == null) {
            int min = Integer.MAX_VALUE;
            for (int dx = -16; dx <= 16; dx++)
                for (int dy = -8; dy <= 8; dy++)
                    for (int dz = -16; dz <= 16; dz++) {
                        m.set(c.getX() + dx, c.getY() + dy, c.getZ() + dz);
                        if (!mc.world.getBlockState(m).isOf(Blocks.OBSIDIAN) || isPortalFrame(m)) continue;
                        if (m.getY() < min) min = m.getY();
                    }
            if (min == Integer.MAX_VALUE) return null;
            autoBaseY = min;
        }
        int base = autoBaseY;
        BlockPos best = null;
        int br = Integer.MAX_VALUE;
        double bd = Double.MAX_VALUE;
        for (int dx = -16; dx <= 16; dx++)
            for (int dy = -8; dy <= 8; dy++)
                for (int dz = -16; dz <= 16; dz++) {
                    m.set(c.getX() + dx, c.getY() + dy, c.getZ() + dz);
                    if (!mc.world.getBlockState(m).isOf(Blocks.OBSIDIAN)) continue;
                    obsSeen++;
                    if (skip.contains(m)) continue;
                    if (isPortalFrame(m)) { frameSeen++; continue; }
                    if (underFeet(p, m)) { underSeen++; continue; }
                    int y = m.getY();
                    int rank = y == base ? 1000 : y < base ? 1001 : y - base - 1;
                    double d = m.getSquaredDistance(c);
                    if (rank < br || (rank == br && d < bd)) { br = rank; bd = d; best = m.toImmutable(); }
                }
        return best;
    }

    /** Blok bezpośrednio pod stopami gracza - jego wykopanie = upadek, więc nigdy go nie ruszamy. */
    private boolean underFeet(ClientPlayerEntity p, BlockPos pos) {
        int feetY = MathHelper.floor(p.getY() + 1e-3);
        if (pos.getY() != feetY - 1) return false;
        Box bb = p.getBoundingBox();
        return pos.getX() >= MathHelper.floor(bb.minX) && pos.getX() <= MathHelper.floor(bb.maxX)
                && pos.getZ() >= MathHelper.floor(bb.minZ) && pos.getZ() <= MathHelper.floor(bb.maxZ);
    }

    /** Wychodzi z portalu na bok (prostopadle do jego płaszczyzny), żeby nie przeniosło z powrotem do Overworldu. */
    private boolean leavePortal(ClientPlayerEntity p) {
        if (!inPortal(p) || ++portalOutTicks > 400) return false;
        BlockPos b = p.getBlockPos();
        var st = mc.world.getBlockState(b);
        if (!st.isOf(Blocks.NETHER_PORTAL)) st = mc.world.getBlockState(b.up());
        Direction.Axis ax = st.contains(Properties.HORIZONTAL_AXIS) ? st.get(Properties.HORIZONTAL_AXIS) : Direction.Axis.X;
        Direction d = ax == Direction.Axis.X ? Direction.SOUTH : Direction.EAST;
        if (!passable(b.offset(d, 1)) || !passable(b.offset(d, 2))) d = d.getOpposite();
        walkTo(new Vec3d(p.getX() + d.getOffsetX() * 3, p.getY(), p.getZ() + d.getOffsetZ() * 3));
        return true;
    }

    private boolean passable(BlockPos pos) {
        return mc.world.getBlockState(pos).getCollisionShape(mc.world, pos).isEmpty()
                && mc.world.getBlockState(pos.up()).getCollisionShape(mc.world, pos.up()).isEmpty();
    }

    /** Zapamiętuje bloki portalu wokół gracza (do ochrony całej ramki, łącznie z narożnikami). */
    private void refreshPortalBlocks() {
        ClientPlayerEntity p = mc.player;
        portalBlocks.clear();
        if (p == null || mc.world == null) return;
        BlockPos c = p.getBlockPos();
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (int dx = -12; dx <= 12; dx++)
            for (int dy = -8; dy <= 8; dy++)
                for (int dz = -12; dz <= 12; dz++) {
                    m.set(c.getX() + dx, c.getY() + dy, c.getZ() + dz);
                    var st = mc.world.getBlockState(m);
                    if (st.isOf(Blocks.NETHER_PORTAL)) {
                        Direction.Axis ax = st.contains(Properties.HORIZONTAL_AXIS) ? st.get(Properties.HORIZONTAL_AXIS) : Direction.Axis.X;
                        portalBlocks.add(new PBlock(m.toImmutable(), ax));
                    }
                }
    }

    /** Ramka portalu: obsydian w płaszczyźnie portalu, w odległości <= 1 (także po skosie = narożniki) od bloku portalu.
     *  Obsydian przed/za portalem (poza płaszczyzną) NIE jest ramką. */
    private boolean isPortalFrame(BlockPos pos) {
        if (!cfg.protectFrame) return false; // domyślnie bot kopie też obsydian ramki portalu (wraca przez /home)
        for (PBlock q : portalBlocks) {
            BlockPos b = q.pos();
            if (Math.abs(b.getY() - pos.getY()) > 1) continue;
            if (q.axis() == Direction.Axis.X) {
                if (pos.getZ() == b.getZ() && Math.abs(b.getX() - pos.getX()) <= 1) return true;
            } else {
                if (pos.getX() == b.getX() && Math.abs(b.getZ() - pos.getZ()) <= 1) return true;
            }
        }
        for (Direction d : Direction.values()) {
            if (mc.world.getBlockState(pos.offset(d)).isOf(Blocks.NETHER_PORTAL)) return true;
        }
        return false;
    }

    private boolean chunkLoaded(int cx, int cz) {
        return mc.world.getChunk(cx, cz, ChunkStatus.FULL, false) != null;
    }

    private boolean fieldLoaded() {
        BlockPos a = cfg.pole1Pos(), b = cfg.pole2Pos();
        if (a == null || b == null) return true;
        for (int cx = Math.min(a.getX(), b.getX()) >> 4; cx <= Math.max(a.getX(), b.getX()) >> 4; cx++)
            for (int cz = Math.min(a.getZ(), b.getZ()) >> 4; cz <= Math.max(a.getZ(), b.getZ()) >> 4; cz++)
                if (!chunkLoaded(cx, cz)) return false;
        return true;
    }

    /** Pole za daleko (niezaładowane) - idź w jego stronę, aż się pojawi. */
    private void approachField(ClientPlayerEntity p) {
        BlockPos a = cfg.pole1Pos(), b = cfg.pole2Pos();
        if (a == null || b == null || fieldLoaded()) return;
        Vec3d c = new Vec3d((a.getX() + b.getX()) / 2.0 + 0.5, p.getY(), (a.getZ() + b.getZ()) / 2.0 + 0.5);
        if (Math.hypot(c.x - p.getX(), c.z - p.getZ()) > 3) walkTo(c);
    }

    // ---------- zbieranie obsydianu z podłogi ----------

    /** Przed /home: jeśli na ziemi leży obsydian, zbierz go. */
    private void finishTrip(String why) {
        info(why);
        if (cfg.collect && inNether() && canPickup(mc.player) && !nearbyObsidian(mc.player).isEmpty()) {
            ignoredItems.clear();
            collectId = -1;
            target = null;
            go(Stage.COLLECT);
        } else {
            goHome(why);
        }
    }

    private void collect(ClientPlayerEntity p) {
        if (!inNether() || !canPickup(p) || ticks > 20 * 30) { goHome("Zebrano obsydian z podłogi"); return; }
        List<ItemEntity> items = nearbyObsidian(p);
        if (items.isEmpty()) { goHome("Zebrano obsydian z podłogi"); return; }
        ItemEntity best = null;
        double bd = Double.MAX_VALUE;
        for (ItemEntity e : items) {
            double d = p.squaredDistanceTo(e);
            if (d < bd) { bd = d; best = e; }
        }
        if (collectId != best.getId()) { collectId = best.getId(); collectTicks = 0; }
        if (++collectTicks > 20 * 6) { ignoredItems.add(best.getId()); collectId = -1; return; }
        if (!walkTo(best.getPos())) { ignoredItems.add(best.getId()); collectId = -1; }
    }

    private List<ItemEntity> nearbyObsidian(ClientPlayerEntity p) {
        BlockPos a = cfg.pole1Pos(), b = cfg.pole2Pos();
        Box box;
        if (a != null && b != null) {
            box = new Box(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()),
                    Math.max(a.getX(), b.getX()) + 1, Math.max(a.getY(), b.getY()) + 1, Math.max(a.getZ(), b.getZ()) + 1).expand(8);
        } else {
            box = p.getBoundingBox().expand(16);
        }
        return mc.world.getEntitiesByClass(ItemEntity.class, box,
                e -> e.getStack().isOf(Items.OBSIDIAN) && !ignoredItems.contains(e.getId()));
    }

    private boolean canPickup(ClientPlayerEntity p) {
        for (int i = 0; i < 36; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (s.isEmpty()) return true;
            if (s.isOf(Items.OBSIDIAN) && s.getCount() < s.getMaxCount()) return true;
        }
        return false;
    }

    private void sendRepair(ClientPlayerEntity p) {
        p.getInventory().selectedSlot = 0;
        p.networkHandler.sendChatCommand("repair");
        repairTicks = 0;
        info("Wysłano /repair");
    }

    // ---------- pomocnicze ----------

    private BlockHitResult rayTo(ClientPlayerEntity p, BlockPos t) {
        BlockHitResult r = mc.world.raycast(new RaycastContext(p.getEyePos(), Vec3d.ofCenter(t),
                RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, p));
        if (r.getType() == HitResult.Type.BLOCK && r.getBlockPos().equals(t)) return r;
        return null;
    }

    /** Pierwszy blok obsydianu na linii do celu (w zasięgu, nie ramka, nie pod stopami) albo null. */
    private BlockPos blocker(ClientPlayerEntity p, BlockPos t) {
        BlockHitResult r = mc.world.raycast(new RaycastContext(p.getEyePos(), Vec3d.ofCenter(t),
                RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, p));
        if (r.getType() != HitResult.Type.BLOCK) return null;
        BlockPos b = r.getBlockPos();
        if (b.equals(t) || !mc.world.getBlockState(b).isOf(Blocks.OBSIDIAN)) return null;
        if (skip.contains(b) || isPortalFrame(b) || underFeet(p, b)) return null;
        if (p.getEyePos().distanceTo(Vec3d.ofCenter(b)) > REACH) return null;
        return b;
    }

    private void lookAt(Vec3d t) {
        ClientPlayerEntity p = mc.player;
        Vec3d e = p.getEyePos();
        double dx = t.x - e.x, dy = t.y - e.y, dz = t.z - e.z;
        double h = Math.sqrt(dx * dx + dz * dz);
        p.setYaw((float) (MathHelper.atan2(dz, dx) * 180.0 / Math.PI) - 90f);
        p.setPitch((float) -(MathHelper.atan2(dy, h) * 180.0 / Math.PI));
    }

    /** Idzie w stronę punktu. Zwraca false, gdy przed botem jest lawa/dziura (wtedy nie idzie). */
    private boolean walkTo(Vec3d t) {
        ClientPlayerEntity p = mc.player;
        double dx = t.x - p.getX(), dz = t.z - p.getZ();
        float yaw = (float) (MathHelper.atan2(dz, dx) * 180.0 / Math.PI) - 90f;
        p.setYaw(yaw);
        p.setPitch(10f);
        double r = Math.toRadians(yaw);
        if (cfg.lavaStop && danger(p, -Math.sin(r), Math.cos(r))) {
            release();
            return false;
        }
        mc.options.forwardKey.setPressed(true);
        mc.options.jumpKey.setPressed(p.horizontalCollision && p.isOnGround());
        walking = true;
        return true;
    }

    private boolean danger(ClientPlayerEntity p, double dx, double dz) {
        BlockPos a = BlockPos.ofFloored(p.getX() + dx * 1.2, p.getY(), p.getZ() + dz * 1.2);
        for (int dy = -1; dy <= 1; dy++) {
            if (mc.world.getBlockState(a.up(dy)).getFluidState().isIn(FluidTags.LAVA)) return true;
        }
        return mc.world.getBlockState(a.down()).isAir()
                && mc.world.getBlockState(a.down(2)).isAir()
                && mc.world.getBlockState(a.down(3)).isAir();
    }

    private void release() {
        mc.options.forwardKey.setPressed(false);
        mc.options.jumpKey.setPressed(false);
    }

    private boolean inNether() { return mc.world != null && mc.world.getRegistryKey() == World.NETHER; }

    private boolean inPortal(ClientPlayerEntity p) {
        BlockPos b = p.getBlockPos();
        return mc.world.getBlockState(b).isOf(Blocks.NETHER_PORTAL) || mc.world.getBlockState(b.up()).isOf(Blocks.NETHER_PORTAL);
    }

    private static boolean goodPick(ItemStack s) {
        return !s.isEmpty() && (s.isOf(Items.DIAMOND_PICKAXE) || s.isOf(Items.NETHERITE_PICKAXE));
    }

    private static boolean pickOk(ItemStack s) {
        return goodPick(s) && (s.getMaxDamage() - s.getDamage()) > 50;
    }

    private int obsStacks(ClientPlayerEntity p) {
        int n = 0;
        for (int i = 0; i < 36; i++) if (p.getInventory().getStack(i).isOf(Items.OBSIDIAN)) n++;
        return n;
    }

    private int emptySlots(ClientPlayerEntity p) {
        int n = 0;
        for (int i = 0; i < 36; i++) if (p.getInventory().getStack(i).isEmpty()) n++;
        return n;
    }

    private boolean needDeposit(ClientPlayerEntity p) {
        int o = obsStacks(p);
        return o >= cfg.depositStacks || (o > 0 && emptySlots(p) == 0);
    }
}
