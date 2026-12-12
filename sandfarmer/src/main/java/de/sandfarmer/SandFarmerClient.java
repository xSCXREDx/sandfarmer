package de.sandfarmer;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public class SandFarmerClient implements ClientModInitializer {

    private enum State {
        FARMING,
        RTP_GUI, RTP_TP,
        SHOP_GUI,
        REPAIR_PREP, REPAIR_THROW, REPAIR_FINISH
    }

    // ================= Einstellungen =================
    private static final int SEARCH_H = 12;          // Suchradius horizontal
    private static final int SEARCH_V = 5;           // Suchradius vertikal
    private static final double REACH = 4.5;         // Abbau-Reichweite

    private static final int GUI_CLICK_DELAY = 10;   // Ticks warten, bis in einer Kiste geklickt wird
    private static final int GUI_TIMEOUT = 100;      // Ticks, bis ein Menü als "geht nicht auf" gilt
    private static final int AFTER_TP_WAIT = 40;     // Ticks warten nach Teleport

    private static final int LOW_DURABILITY = 20;    // Unter dieser Restdurability wird repariert
    // Klickfolge im /shop (Slot-Nummern wie im Spiel gezählt, also ab 1: 14, 15, 18, 24).
    // Die Mod rechnet automatisch auf den Index (ab 0) um. Zählt dein Server ab 0, nimm SHOP_ONE_BASED = false.
    private static final int[] SHOP_CLICKS = {14, 15, 18, 24};
    private static final boolean SHOP_ONE_BASED = true;
    private static final int THROW_TIMEOUT = 600;    // max. Ticks fürs Werfen der Flaschen

    // ================= Zustand =================
    private static KeyBinding toggleKey;
    private static boolean enabled = false;
    private static State state = State.FARMING;
    private static int timer = 0;
    private static int guiTicks = 0;
    private static int lastSyncId = -1;
    private static int shopStep = 0;
    private static Vec3d posBeforeTp = null;
    private static boolean teleported = false;
    private static int shovelSlot = -1;
    private static int bottleSlot = 8;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.sandfarmer.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_R,
                KeyBinding.Category.create(Identifier.of("sandfarmer", "main"))));
        ClientTickEvents.END_CLIENT_TICK.register(SandFarmerClient::tick);
    }

    private static void setState(State s) {
        state = s;
        timer = 0;
        guiTicks = 0;
    }

    private static void tick(MinecraftClient client) {
        while (toggleKey.wasPressed()) {
            enabled = !enabled;
            setState(State.FARMING);
            stopMoving(client);
            if (client.player != null) {
                client.player.sendMessage(Text.literal("§6[SandFarmer] " + (enabled ? "§aAN" : "§cAUS")), true);
            }
        }
        if (!enabled || client.player == null || client.world == null || client.interactionManager == null) return;

        timer++;
        switch (state) {
            case FARMING -> farm(client);
            case RTP_GUI -> rtpGui(client);
            case RTP_TP -> rtpTeleport(client);
            case SHOP_GUI -> shopGui(client);
            case REPAIR_PREP -> repairPrep(client);
            case REPAIR_THROW -> repairThrow(client);
            case REPAIR_FINISH -> repairFinish(client);
        }
    }

    private static void fail(MinecraftClient client, String msg) {
        enabled = false;
        stopMoving(client);
        setState(State.FARMING);
        if (client.player != null) {
            client.player.sendMessage(Text.literal("§c[SandFarmer] " + msg + " - Mod ausgeschaltet."), false);
        }
    }

    // ================= Farmen =================

    private static void farm(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (client.currentScreen != null) return;

        // Schaufel fast kaputt? -> Reparatur
        int sh = findShovel(player);
        if (sh != -1) {
            ItemStack s = player.getInventory().getStack(sh);
            if (s.isDamageable() && s.getMaxDamage() - s.getDamage() <= LOW_DURABILITY) {
                stopMoving(client);
                shovelSlot = sh;
                startRepair(client);
                return;
            }
        }

        List<BlockPos> sand = findSand(client);
        if (sand.isEmpty()) {
            stopMoving(client);
            startRtp(client);
            return;
        }

        selectShovel(player);

        for (BlockPos pos : sand) {
            Vec3d eye = player.getEyePos();
            if (eye.distanceTo(Vec3d.ofCenter(pos)) > REACH) break; // Liste ist nach Entfernung sortiert
            aimAt(player, Vec3d.ofCenter(pos));
            HitResult hit = player.raycast(REACH, 0f, false);
            if (hit instanceof BlockHitResult bhr && bhr.getBlockPos().equals(pos)) {
                stopMoving(client);
                client.interactionManager.updateBlockBreakingProgress(pos, bhr.getSide());
                player.swingHand(Hand.MAIN_HAND);
                return;
            }
        }

        // Nichts erreichbar -> zum nächsten Sand laufen
        Vec3d t = Vec3d.ofCenter(sand.get(0));
        float yaw = (float) (Math.toDegrees(Math.atan2(t.z - player.getZ(), t.x - player.getX())) - 90.0);
        player.setYaw(yaw);
        player.setPitch(0f);
        client.options.forwardKey.setPressed(true);
        client.options.sprintKey.setPressed(true);
        client.options.jumpKey.setPressed(player.horizontalCollision);
    }

    private static List<BlockPos> findSand(MinecraftClient client) {
        BlockPos base = client.player.getBlockPos();
        Vec3d eye = client.player.getEyePos();
        List<BlockPos> result = new ArrayList<>();
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (int x = -SEARCH_H; x <= SEARCH_H; x++) {
            for (int y = -SEARCH_V; y <= SEARCH_V; y++) {
                for (int z = -SEARCH_H; z <= SEARCH_H; z++) {
                    m.set(base.getX() + x, base.getY() + y, base.getZ() + z);
                    Block b = client.world.getBlockState(m).getBlock();
                    if (b == Blocks.SAND || b == Blocks.RED_SAND) {
                        result.add(m.toImmutable());
                    }
                }
            }
        }
        result.sort(Comparator.comparingDouble(pos -> eye.squaredDistanceTo(Vec3d.ofCenter(pos))));
        return result;
    }

    private static void aimAt(ClientPlayerEntity player, Vec3d target) {
        Vec3d eye = player.getEyePos();
        double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        player.setYaw((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
        player.setPitch((float) -Math.toDegrees(Math.atan2(dy, horiz)));
    }

    private static int findShovel(ClientPlayerEntity player) {
        for (int i = 0; i < 9; i++) {
            if (player.getInventory().getStack(i).isIn(ItemTags.SHOVELS)) return i;
        }
        return -1;
    }

    private static void selectShovel(ClientPlayerEntity player) {
        int i = findShovel(player);
        if (i != -1) player.getInventory().setSelectedSlot(i);
    }

    private static void stopMoving(MinecraftClient client) {
        client.options.forwardKey.setPressed(false);
        client.options.sprintKey.setPressed(false);
        client.options.jumpKey.setPressed(false);
    }

    private static void click(MinecraftClient client, GenericContainerScreen screen, int slot) {
        client.interactionManager.clickSlot(
                screen.getScreenHandler().syncId, slot, 0, SlotActionType.PICKUP, client.player);
    }

    // ================= /rtp =================

    private static void startRtp(MinecraftClient client) {
        posBeforeTp = new Vec3d(client.player.getX(), client.player.getY(), client.player.getZ());
        client.player.networkHandler.sendChatCommand("rtp");
        setState(State.RTP_GUI);
    }

    private static void rtpGui(MinecraftClient client) {
        if (client.currentScreen instanceof GenericContainerScreen screen) {
            if (++guiTicks >= GUI_CLICK_DELAY) {
                click(client, screen, 0); // erster Slot
                setState(State.RTP_TP);
                teleported = false;
            }
        } else if (timer > GUI_TIMEOUT) {
            startRtp(client); // Kiste ging nicht auf -> nochmal
        }
    }

    private static void rtpTeleport(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        if (!teleported && posBeforeTp != null
                && new Vec3d(p.getX(), p.getY(), p.getZ()).distanceTo(posBeforeTp) > 20) {
            teleported = true;
            timer = 0;
        }
        if (teleported && timer >= AFTER_TP_WAIT) {
            setState(State.FARMING);
        } else if (!teleported && timer > 200) {
            setState(State.FARMING); // Teleport hat nicht geklappt -> neu versuchen
        }
    }

    // ================= Reparatur mit XP-Flaschen =================

    private static boolean hasBottles(ClientPlayerEntity p) {
        return findBottleHotbar(p) != -1 || findBottleInv(p) != -1;
    }

    private static int findBottleHotbar(ClientPlayerEntity p) {
        for (int i = 0; i < 9; i++) {
            if (p.getInventory().getStack(i).isOf(Items.EXPERIENCE_BOTTLE)) return i;
        }
        return -1;
    }

    private static int findBottleInv(ClientPlayerEntity p) {
        for (int i = 9; i < 36; i++) {
            if (p.getInventory().getStack(i).isOf(Items.EXPERIENCE_BOTTLE)) return i;
        }
        return -1;
    }

    private static void startRepair(MinecraftClient client) {
        if (hasBottles(client.player)) {
            setState(State.REPAIR_PREP);
        } else {
            client.player.networkHandler.sendChatCommand("shop");
            shopStep = 0;
            lastSyncId = -1;
            setState(State.SHOP_GUI);
        }
    }

    private static void shopGui(MinecraftClient client) {
        boolean newMenu = client.currentScreen instanceof GenericContainerScreen sc
                && (sc.getScreenHandler().syncId != lastSyncId || timer > 40);

        if (newMenu) {
            GenericContainerScreen screen = (GenericContainerScreen) client.currentScreen;
            if (++guiTicks >= GUI_CLICK_DELAY) {
                int slot = SHOP_CLICKS[shopStep] - (SHOP_ONE_BASED ? 1 : 0);
                lastSyncId = screen.getScreenHandler().syncId;
                click(client, screen, slot);
                shopStep++;
                if (shopStep >= SHOP_CLICKS.length) {
                    setState(State.REPAIR_PREP);
                } else {
                    timer = 0;
                    guiTicks = 0;
                }
            }
        } else if (timer > GUI_TIMEOUT) {
            fail(client, "Shop-Menü (Schritt " + (shopStep + 1) + ") hat sich nicht geöffnet");
        }
    }

    private static void sendOffhandSwap(ClientPlayerEntity p) {
        p.networkHandler.sendPacket(new PlayerActionC2SPacket(
                PlayerActionC2SPacket.Action.SWAP_ITEMS_WITH_OFFHAND, BlockPos.ORIGIN, Direction.DOWN));
    }

    private static void repairPrep(MinecraftClient client) {
        ClientPlayerEntity p = client.player;

        if (timer == 10) {
            if (client.currentScreen != null) p.closeHandledScreen();
            if (shovelSlot == -1) shovelSlot = findShovel(p);
            bottleSlot = (shovelSlot == 8) ? 7 : 8;
            if (findBottleHotbar(p) == -1) {
                int inv = findBottleInv(p);
                if (inv == -1) {
                    fail(client, "Keine XP-Flaschen gefunden");
                    return;
                }
                // XP-Flaschen aus dem Inventar in die Hotbar tauschen
                client.interactionManager.clickSlot(
                        p.playerScreenHandler.syncId, inv, bottleSlot, SlotActionType.SWAP, p);
            }
        } else if (timer == 16) {
            // Schaufel in die Zweithand
            p.getInventory().setSelectedSlot(shovelSlot);
            sendOffhandSwap(p);
        } else if (timer > 16) {
            if (p.getOffHandStack().isIn(ItemTags.SHOVELS)) {
                int b = findBottleHotbar(p);
                if (b == -1) {
                    fail(client, "Keine XP-Flaschen in der Hotbar");
                    return;
                }
                p.getInventory().setSelectedSlot(b);
                setState(State.REPAIR_THROW);
            } else if (timer > 60) {
                fail(client, "Schaufel konnte nicht in die Zweithand gelegt werden");
            }
        }
    }

    private static void repairThrow(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        ItemStack off = p.getOffHandStack();

        if (off.getDamage() == 0 || timer > THROW_TIMEOUT) {
            setState(State.REPAIR_FINISH);
            return;
        }
        if (!p.getMainHandStack().isOf(Items.EXPERIENCE_BOTTLE)) {
            int b = findBottleHotbar(p);
            if (b == -1) {
                setState(State.REPAIR_FINISH);
                return;
            }
            p.getInventory().setSelectedSlot(b);
            return;
        }
        p.setPitch(90f); // nach unten werfen, damit die XP-Kugeln direkt eingesammelt werden
        if (timer % 3 == 0) {
            client.interactionManager.interactItem(p, Hand.MAIN_HAND);
            p.swingHand(Hand.MAIN_HAND);
        }
    }

    private static void repairFinish(MinecraftClient client) {
        ClientPlayerEntity p = client.player;
        p.setPitch(90f);

        if (timer == 20) {
            // Schaufel zurück in die Haupthand
            p.getInventory().setSelectedSlot(shovelSlot);
            sendOffhandSwap(p);
        } else if (timer == 28) {
            ItemStack s = p.getMainHandStack();
            if (!s.isIn(ItemTags.SHOVELS)) {
                fail(client, "Schaufel nicht zurückgetauscht");
            } else if (s.getMaxDamage() - s.getDamage() <= LOW_DURABILITY) {
                fail(client, "Schaufel wurde nicht repariert (kein Mending?)");
            } else {
                shovelSlot = -1;
                setState(State.FARMING);
            }
        }
    }
}
