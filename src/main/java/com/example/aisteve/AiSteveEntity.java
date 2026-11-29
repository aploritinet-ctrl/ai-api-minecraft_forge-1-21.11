package com.example.aisteve;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.FloatGoal;
import net.minecraft.world.entity.ai.goal.LookAtPlayerGoal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.util.*;

public class AiSteveEntity extends PathfinderMob {
    public final SimpleContainer inv = new SimpleContainer(36);
    public UUID owner = null; // игрок, которому принадлежит Стив

    private final ArrayDeque<Step> queue = new ArrayDeque<>();
    private final ArrayDeque<String> log = new ArrayDeque<>();
    private final Set<BlockPos> badTargets = new HashSet<>();
    private Step cur = null;
    private BlockPos mineTarget = null;
    private LivingEntity attackTarget = null;
    private LivingEntity defendTarget = null;
    private Vec3 lastPos = Vec3.ZERO;
    private int stuckTicks = 0;
    private int attackCooldown = 0;
    private int breakDelay = 0;

    private static final Set<String> FUZZY = Set.of("log", "ore", "planks", "leaves", "flower", "sapling", "wool");

    public AiSteveEntity(EntityType<? extends PathfinderMob> type, Level level) {
        super(type, level);
        setCustomName(Component.literal("AI Steve"));
        setCustomNameVisible(true);
        setPersistenceRequired();
    }

    /** Стив не сохраняется в мир: после перезахода его просто спавнят заново (никаких «осиротевших» Стивов). */
    @Override
    public boolean shouldBeSaved() { return false; }

    @Override
    protected void registerGoals() {
        goalSelector.addGoal(0, new FloatGoal(this));
        goalSelector.addGoal(8, new LookAtPlayerGoal(this, Player.class, 8.0f));
    }

    public static AttributeSupplier.Builder createAttributes() {
        return PathfinderMob.createMobAttributes()
                .add(Attributes.MAX_HEALTH, 40)
                .add(Attributes.MOVEMENT_SPEED, 0.3)
                .add(Attributes.ATTACK_DAMAGE, 6)
                .add(Attributes.FOLLOW_RANGE, 64);
    }

    // ---------------------------------------------------------------- план

    public void setPlan(List<Step> steps) {
        queue.clear();
        cur = null;
        mineTarget = null;
        attackTarget = null;
        badTargets.clear();
        getNavigation().stop();
        queue.addAll(steps);
    }

    private void addLog(String s) {
        log.addLast(s);
        while (log.size() > 6) log.removeFirst();
    }

    private void say(ServerLevel sl, String t) {
        for (ServerPlayer p : sl.players()) p.sendSystemMessage(Component.literal("<AI Steve> " + t));
    }

    private void fail(ServerLevel sl, String msg) {
        addLog("ПРОВАЛ: " + msg);
        say(sl, msg);
        queue.clear();
    }

    /** Хозяин Стива (или ближайший игрок, если хозяин не задан / в другом измерении). */
    private Player owner(ServerLevel sl) {
        Player p = null;
        if (owner != null) p = sl.getServer().getPlayerList().getPlayer(owner);
        if (p == null) p = sl.getNearestPlayer(this, 256);
        if (p != null && p.level() != sl) return null;
        return p;
    }

    // ---------------------------------------------------------------- восприятие мира

    static String blockPath(BlockState st) { return BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath(); }
    static String typePath(Entity e) { return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath(); }

    private String inventoryText() {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty()) m.merge(BuiltInRegistries.ITEM.getKey(s.getItem()).getPath(), s.getCount(), Integer::sum);
        }
        if (m.isEmpty()) return "пусто";
        StringBuilder sb = new StringBuilder();
        m.forEach((k, v) -> sb.append(v).append("x ").append(k).append(", "));
        return sb.toString();
    }

    /** Описание мира для ИИ (вызывается только когда игрок написал сообщение). */
    public String describeWorld(ServerLevel sl, Player requester) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "Стив (ты): x=%.0f y=%.0f z=%.0f, HP %.0f/%.0f\n",
                getX(), getY(), getZ(), getHealth(), getMaxHealth()));
        if (requester != null) sb.append(String.format(Locale.ROOT,
                "Игрок-хозяин %s: x=%.0f y=%.0f z=%.0f, HP %.0f, креатив=%s, до него %.0f блоков\n",
                requester.getName().getString(), requester.getX(), requester.getY(), requester.getZ(),
                requester.getHealth(), requester.isCreative(), (double) distanceTo(requester)));
        StringBuilder others = new StringBuilder();
        for (ServerPlayer sp : sl.players())
            if (requester == null || !sp.getUUID().equals(requester.getUUID()))
                others.append(sp.getName().getString()).append(String.format(Locale.ROOT, " (%.0f,%.0f,%.0f); ", sp.getX(), sp.getY(), sp.getZ()));
        if (others.length() > 0) sb.append("Другие игроки: ").append(others).append("\n");
        sb.append("Время суток (тики, ночь примерно 13000-23000): ").append(sl.getDayTime() % 24000)
                .append(sl.isRaining() ? ", идёт дождь" : "").append("\n");
        sb.append("Текущий шаг: ").append(cur == null ? "нет (стоишь)" : cur.type)
                .append(", шагов в очереди: ").append(queue.size()).append("\n");
        sb.append("Инвентарь Стива: ").append(inventoryText()).append("\n");
        if (!log.isEmpty()) sb.append("События прошлых планов: ").append(String.join("; ", log)).append("\n");

        List<Entity> near = new ArrayList<>(sl.getEntities(this, getBoundingBox().inflate(24),
                e -> e instanceof LivingEntity && !(e instanceof Player)));
        near.sort(Comparator.comparingDouble(e -> distanceToSqr(e)));
        sb.append("Существа рядом (24 блока): ");
        if (near.isEmpty()) sb.append("никого");
        int n = 0;
        for (Entity e : near) {
            if (n++ >= 12) break;
            sb.append(typePath(e)).append(String.format(Locale.ROOT, " (%.0f,%.0f,%.0f; %.0f бл.); ",
                    e.getX(), e.getY(), e.getZ(), (double) distanceTo(e)));
        }
        sb.append("\n");

        Map<String, Integer> counts = new HashMap<>();
        Map<String, BlockPos> nearest = new HashMap<>();
        Map<String, Double> nd = new HashMap<>();
        BlockPos o = blockPosition();
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int dx = -16; dx <= 16; dx++)
            for (int dz = -16; dz <= 16; dz++)
                for (int dy = -6; dy <= 8; dy++) {
                    m.set(o.getX() + dx, o.getY() + dy, o.getZ() + dz);
                    if (!sl.hasChunkAt(m)) continue;
                    BlockState st = sl.getBlockState(m);
                    if (st.isAir()) continue;
                    String id = blockPath(st);
                    counts.merge(id, 1, Integer::sum);
                    if (interesting(id)) {
                        double d = dx * dx + dy * dy + dz * dz;
                        Double old = nd.get(id);
                        if (old == null || d < old) { nd.put(id, d); nearest.put(id, m.immutable()); }
                    }
                }
        sb.append("Самые частые блоки вокруг (радиус 16): ");
        counts.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(8)
                .forEach(en -> sb.append(en.getKey()).append(" x").append(en.getValue()).append(", "));
        sb.append("\nБлижайшие важные блоки (дерево, руды, вода, лава, верстак, сундук, печь, кровать): ");
        if (nearest.isEmpty()) sb.append("не видно");
        nearest.entrySet().stream().sorted(Comparator.comparingDouble(en -> nd.get(en.getKey()))).limit(10)
                .forEach(en -> sb.append(en.getKey()).append(String.format(Locale.ROOT, " (%d,%d,%d); ",
                        en.getValue().getX(), en.getValue().getY(), en.getValue().getZ())));
        return sb.toString();
    }

    private static boolean interesting(String id) {
        return id.contains("log") || id.contains("_ore") || id.equals("water") || id.equals("lava")
                || id.equals("crafting_table") || id.equals("chest") || id.equals("furnace") || id.contains("_bed");
    }

    // ---------------------------------------------------------------- поиск

    static boolean matches(BlockState st, String want) {
        String w = want.toLowerCase(Locale.ROOT).replace("minecraft:", "").trim();
        if (w.equals("wood") || w.equals("tree") || w.equals("дерево")) w = "log";
        String id = blockPath(st);
        return id.equals(w) || (FUZZY.contains(w) && id.contains(w));
    }

    /** Ищет ближайший блок «слоями» от центра и останавливается на первом найденном — быстро. */
    private BlockPos findBlock(ServerLevel sl, String want, int rxz, int ry) {
        BlockPos o = blockPosition();
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int r = 0; r <= rxz; r++) {
            BlockPos best = null;
            double bd = Double.MAX_VALUE;
            for (int dx = -r; dx <= r; dx++)
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue; // только внешний слой
                    for (int dy = -ry; dy <= ry; dy++) {
                        m.set(o.getX() + dx, o.getY() + dy, o.getZ() + dz);
                        if (!sl.hasChunkAt(m)) continue;
                        BlockState st = sl.getBlockState(m);
                        if (st.isAir() || !matches(st, want)) continue;
                        if (badTargets.contains(m)) continue;
                        double d = dx * dx + dz * dz + dy * dy;
                        if (d < bd) { bd = d; best = m.immutable(); }
                    }
                }
            if (best != null) return best;
        }
        return null;
    }

    private LivingEntity findTarget(ServerLevel sl, String spec, Player owner) {
        String raw = spec == null ? "" : spec.trim();
        String s = raw.toLowerCase(Locale.ROOT).replace("minecraft:", "");
        if (s.equals("player") || s.equals("me") || s.equals("игрок") || s.equals("owner")) return owner;
        for (ServerPlayer sp : sl.players())
            if (sp.getName().getString().equalsIgnoreCase(raw)) return sp; // цель — игрок по имени
        LivingEntity best = null;
        double bd = Double.MAX_VALUE;
        for (LivingEntity e : sl.getEntitiesOfClass(LivingEntity.class, getBoundingBox().inflate(24),
                x -> x != this && x.isAlive() && !(x instanceof Player))) {
            String id = typePath(e);
            boolean ok = switch (s) {
                case "", "hostile", "monster", "mob", "nearest" -> e instanceof Monster;
                case "animal", "animals" -> !(e instanceof Monster) && e.getType().getCategory() == MobCategory.CREATURE;
                case "any" -> true;
                default -> id.equals(s) || id.contains(s);
            };
            if (!ok) continue;
            double d = distanceToSqr(e);
            if (d < bd) { bd = d; best = e; }
        }
        return best;
    }

    // ---------------------------------------------------------------- движение и бой

    private static Vec3 center(BlockPos b) { return new Vec3(b.getX() + 0.5, b.getY(), b.getZ() + 0.5); }

    /** Идти к точке; путь пересчитывается не каждый тик, чтобы Стив не дёргался. */
    private void walk(Vec3 t, double speed) {
        if (getNavigation().isDone() || tickCount % 10 == 0) getNavigation().moveTo(t.x, t.y, t.z, speed);
    }

    private void engage(ServerLevel sl, LivingEntity t) {
        getLookControl().setLookAt(t, 30f, 30f);
        if (distanceToSqr(t) > 6.0) {
            walk(t.position(), 1.3);
        } else {
            getNavigation().stop();
            if (attackCooldown <= 0) {
                swing(InteractionHand.MAIN_HAND);
                doHurtTarget(sl, t);
                attackCooldown = 12;
            }
        }
    }

    /** Когда плана нет — защищается от мобов рядом. Поиск врагов не каждый тик. */
    private void idleDefense(ServerLevel sl, Player p) {
        if (tickCount % 10 == 0) {
            LivingEntity t = findTarget(sl, "hostile", p);
            defendTarget = (t != null && distanceToSqr(t) < 64) ? t : null;
        }
        if (defendTarget != null && defendTarget.isAlive()) engage(sl, defendTarget);
        else defendTarget = null;
    }

    // ---------------------------------------------------------------- выполнение шагов

    @Override
    public void aiStep() {
        super.aiStep();
        if (!(level() instanceof ServerLevel sl)) return;
        if (attackCooldown > 0) attackCooldown--;
        if (breakDelay > 0) breakDelay--;
        Player p = owner(sl);

        // антизастревание
        if (!getNavigation().isDone()) {
            if (position().distanceToSqr(lastPos) < 0.0004) stuckTicks++; else stuckTicks = 0;
            if (stuckTicks > 15 && onGround()) getJumpControl().jump();
            if (stuckTicks > 60) { getNavigation().stop(); stuckTicks = 0; }
        } else {
            stuckTicks = 0;
        }
        lastPos = position();

        if (cur == null) {
            cur = queue.poll();
            if (cur == null) { idleDefense(sl, p); return; }
            cur.ticks = 0;
            mineTarget = null;
            attackTarget = null;
        }
        cur.ticks++;
        boolean finished = false;

        switch (cur.type) {
            case "goto" -> {
                walk(new Vec3(cur.x, cur.y, cur.z), 1.1);
                if (distanceToSqr(cur.x, cur.y, cur.z) < 6) finished = true;
                else if (cur.ticks > 15 && getNavigation().isDone()) {
                    fail(sl, "не могу дойти до точки " + (int) cur.x + " " + (int) cur.y + " " + (int) cur.z);
                    finished = true;
                } else if (cur.ticks > 2400) { fail(sl, "слишком долго иду"); finished = true; }
            }
            case "goto_block" -> {
                if (mineTarget == null && cur.ticks % 20 == 1) mineTarget = findBlock(sl, cur.block, 32, 16);
                if (mineTarget == null) {
                    if (cur.ticks > 25) { fail(sl, "не нашёл блок " + cur.block + " рядом"); finished = true; }
                    break;
                }
                Vec3 c = center(mineTarget);
                walk(c, 1.1);
                if (distanceToSqr(c.x, c.y + 0.5, c.z) < 12) finished = true;
                else if (cur.ticks > 2400) { fail(sl, "не дошёл до " + cur.block); finished = true; }
            }
            case "come" -> {
                if (p == null) { finished = true; break; }
                walk(p.position(), 1.2);
                if (distanceTo(p) < 3 || cur.ticks > 1800) finished = true;
            }
            case "follow" -> {
                if (p == null) break;
                double d = distanceTo(p);
                if (tickCount % 10 == 0) {
                    LivingEntity en = findTarget(sl, "hostile", p);
                    defendTarget = (en != null && distanceToSqr(en) < 100) ? en : null;
                }
                if (defendTarget != null && defendTarget.isAlive()) { engage(sl, defendTarget); break; }
                if (d > 40) { setPos(p.getX() + 1, p.getY(), p.getZ()); getNavigation().stop(); }
                else if (d > 4.5) walk(p.position(), d > 10 ? 1.3 : 1.1);
                else if (d < 3) getNavigation().stop();
            }
            case "stay" -> { getNavigation().stop(); finished = true; }
            case "wait" -> { if (cur.ticks >= cur.sec * 20) finished = true; }
            case "say" -> { say(sl, cur.text); finished = true; }
            case "attack" -> {
                if (attackTarget == null || !attackTarget.isAlive() || tickCount % 20 == 0)
                    attackTarget = findTarget(sl, cur.target, p);
                LivingEntity t = attackTarget;
                if (t == null || !t.isAlive()) {
                    if (cur.done == 0) fail(sl, "нет цели: " + (cur.target.isEmpty() ? "враги" : cur.target));
                    else addLog("цель уничтожена: " + cur.target);
                    finished = true;
                    break;
                }
                if (cur.done == 0 && t instanceof Player tp) {
                    if (!AiSteveMod.allowAttackPlayers) {
                        fail(sl, "на этом сервере запрещено атаковать игроков");
                        finished = true;
                        break;
                    }
                    if (tp.isCreative() || tp.isSpectator()) {
                        fail(sl, tp.getName().getString() + " в креативе или наблюдателе — урон не проходит (можно командой /kill)");
                        finished = true;
                        break;
                    }
                }
                cur.done = 1;
                engage(sl, t);
                if (cur.ticks > 3600) { fail(sl, "не смог убить цель"); finished = true; }
            }
            case "mine" -> finished = tickMine(sl);
            case "collect" -> {
                ItemEntity best = null;
                double bd = Double.MAX_VALUE;
                for (ItemEntity it : sl.getEntitiesOfClass(ItemEntity.class, getBoundingBox().inflate(16))) {
                    double d = distanceToSqr(it);
                    if (d < bd) { bd = d; best = it; }
                }
                if (best == null || cur.ticks > 900) { finished = true; break; }
                walk(best.position(), 1.2);
                if (distanceToSqr(best) < 2.5) {
                    ItemStack left = inv.addItem(best.getItem().copy());
                    if (left.isEmpty()) best.discard(); else best.setItem(left);
                    cur.done++;
                }
            }
            case "place" -> {
                BlockPos bp = BlockPos.containing(cur.x, cur.y, cur.z);
                Vec3 c = center(bp);
                if (distanceToSqr(c.x, c.y + 0.5, c.z) > 20) {
                    walk(c, 1.1);
                    if (cur.ticks > 600) { fail(sl, "не дошёл до места установки блока"); finished = true; }
                    break;
                }
                int slot = findItemSlot(cur.block);
                if (slot < 0) { fail(sl, "в инвентаре нет блока " + cur.block); finished = true; break; }
                BlockState here = sl.getBlockState(bp);
                if (!here.isAir() && !here.canBeReplaced()) { fail(sl, "место для блока занято"); finished = true; break; }
                ItemStack st = inv.getItem(slot);
                BlockState newState = ((BlockItem) st.getItem()).getBlock().defaultBlockState();
                // нельзя ставить блок внутрь существа (себя, игрока, моба) — иначе оно задохнётся
                if (!sl.isUnobstructed(newState, bp, CollisionContext.empty())) {
                    fail(sl, "в этом месте стоит существо — блок туда не поставить");
                    finished = true;
                    break;
                }
                sl.setBlock(bp, newState, 3);
                st.shrink(1);
                swing(InteractionHand.MAIN_HAND);
                finished = true;
            }
            case "break" -> {
                BlockPos bp = BlockPos.containing(cur.x, cur.y, cur.z);
                Vec3 c = center(bp);
                if (distanceToSqr(c.x, c.y + 0.5, c.z) > 20) {
                    walk(c, 1.1);
                    if (cur.ticks > 600) { fail(sl, "не дошёл до блока"); finished = true; }
                    break;
                }
                BlockState st = sl.getBlockState(bp);
                if (st.isAir() || st.getDestroySpeed(sl, bp) < 0) {
                    fail(sl, "там нечего ломать (воздух или неразрушимый блок)");
                    finished = true;
                    break;
                }
                collectDrops(sl, bp, st);
                swing(InteractionHand.MAIN_HAND);
                sl.destroyBlock(bp, false);
                finished = true;
            }
            case "command" -> {
                if (p instanceof ServerPlayer sp) {
                    String cmd = cur.text.startsWith("/") ? cur.text.substring(1) : cur.text;
                    try {
                        sl.getServer().getCommands().performPrefixedCommand(sp.createCommandSourceStack(), cmd);
                        addLog("выполнил команду /" + cmd);
                    } catch (Exception e) {
                        fail(sl, "команда не сработала: " + e.getMessage());
                    }
                }
                finished = true;
            }
            case "give" -> {
                if (p == null) { finished = true; break; }
                walk(p.position(), 1.2);
                if (distanceTo(p) < 3) {
                    for (int i = 0; i < inv.getContainerSize(); i++) {
                        ItemStack s = inv.removeItemNoUpdate(i);
                        if (!s.isEmpty()) spawnAtLocation(sl, s);
                    }
                    addLog("отдал игроку все вещи");
                    finished = true;
                } else if (cur.ticks > 1800) { fail(sl, "не смог дойти до игрока"); finished = true; }
            }
            default -> finished = true;
        }
        if (finished) { cur = null; mineTarget = null; attackTarget = null; }
    }

    private void collectDrops(ServerLevel sl, BlockPos pos, BlockState st) {
        for (ItemStack drop : Block.getDrops(st, sl, pos, sl.getBlockEntity(pos), this, ItemStack.EMPTY)) {
            ItemStack left = inv.addItem(drop);
            if (!left.isEmpty()) spawnAtLocation(sl, left);
        }
    }

    private int findItemSlot(String want) {
        String w = want.toLowerCase(Locale.ROOT).replace("minecraft:", "").trim();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty() || !(s.getItem() instanceof BlockItem bi)) continue;
            String id = BuiltInRegistries.BLOCK.getKey(bi.getBlock()).getPath();
            if (id.equals(w) || (FUZZY.contains(w) && id.contains(w))) return i;
        }
        return -1;
    }

    private boolean tickMine(ServerLevel sl) {
        if (cur.done >= cur.count) { addLog("добыл " + cur.done + " x " + cur.block); return true; }
        if (cur.ticks > 7200) { fail(sl, "слишком долго добываю " + cur.block); return true; }
        if (mineTarget != null && !matches(sl.getBlockState(mineTarget), cur.block)) mineTarget = null;
        if (mineTarget == null && cur.ticks % 10 == 1) {
            mineTarget = findBlock(sl, cur.block, 24, 12);
            cur.stuck = 0;
            if (mineTarget == null) {
                if (cur.done > 0) {
                    addLog("добыл " + cur.done + " из " + cur.count + " x " + cur.block + ", больше рядом нет");
                    say(sl, "Добыл " + cur.done + ", больше рядом нет.");
                } else {
                    fail(sl, "не нашёл " + cur.block + " в радиусе 24 блоков");
                }
                return true;
            }
        }
        if (mineTarget == null) return false;
        Vec3 c = center(mineTarget);
        if (distanceToSqr(c.x, c.y + 0.5, c.z) < 20) {
            getNavigation().stop();
            getLookControl().setLookAt(c.x, c.y + 0.5, c.z);
            if (breakDelay > 0) return false;
            BlockState st = sl.getBlockState(mineTarget);
            if (st.getDestroySpeed(sl, mineTarget) < 0) { badTargets.add(mineTarget); mineTarget = null; return false; }
            collectDrops(sl, mineTarget, st);
            swing(InteractionHand.MAIN_HAND);
            sl.destroyBlock(mineTarget, false);
            mineTarget = null;
            cur.done++;
            breakDelay = 6;
        } else {
            walk(c, 1.1);
            if (getNavigation().isDone()) cur.stuck++; else cur.stuck = 0;
            if (cur.stuck > 40) { // не можем добраться до этого блока — ищем другой
                badTargets.add(mineTarget);
                mineTarget = null;
                cur.stuck = 0;
            }
        }
        return false;
    }
}
