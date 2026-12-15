package com.bonebot;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.client.gui.screens.inventory.AnvilScreen;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.*;

import java.lang.reflect.Field;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class BoneBot implements ClientModInitializer {
    static final double MIN_PRICE = 100, MAX_PRICE = 400;

    // "$150 each", "$1.2K ea", "$150/item", "Price per item: $150"
    static final Pattern PRICE = Pattern.compile(
        "\\$\\s*([\\d,]*\\.?\\d+)\\s*([kmb]?)\\s*(?:each|ea\\b|per\\b|/)"
      + "|(?:price (?:per|each)|each\\s*:|per item)[^\\n$]*\\$\\s*([\\d,]*\\.?\\d+)\\s*([kmb]?)");
    static final Pattern PAGE = Pattern.compile("(\\d+)\\s*/\\s*(\\d+)");

    private KeyMapping toggleKey;
    private boolean enabled, stuckWithBones, searched, warned, reported;
    private int delay, pageHops, anvilStage, idleTicks, waits;

    public void onInitializeClient() {
        KeyMapping.Category cat = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("bonebot", "main"));
        toggleKey = KeyBindingHelper.registerKeyBinding(
            new KeyMapping("key.bonebot.toggle", InputConstants.Type.KEYSYM, 82, cat));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void say(Minecraft mc, String s) {
        System.out.println("[BoneBot] " + s);
        if (mc.player != null) mc.player.displayClientMessage(Component.literal("[BoneBot] " + s), false);
    }

    private void click(Minecraft mc, AbstractContainerMenu m, int slot, ClickType type) {
        mc.gameMode.handleInventoryMouseClick(m.containerId, slot, 0, type, mc.player);
    }

    private void tick(Minecraft mc) {
        while (toggleKey.consumeClick()) {
            enabled = !enabled;
            delay = pageHops = anvilStage = waits = 0;
            searched = reported = false;
            say(mc, enabled ? "ON" : "OFF");
        }
        if (!enabled || mc.player == null || mc.gameMode == null) return;
        if (delay > 0) { delay--; return; }

        LocalPlayer p = mc.player;
        Screen screen = mc.screen;

        if (screen instanceof ContainerScreen cs) {
            idleTicks = 0;
            String title = cs.getTitle().getString();
            AbstractContainerMenu m = cs.getMenu();
            int n = m.slots.size() - 36;
            boolean buying = title.contains("Buy stacks") || title.contains("Buying") || title.contains("Mob Drops");

            if (buying && inventoryFull(p)) {
                stuckWithBones = true;
                p.closeContainer();
                delay = 1;
            } else if (title.contains("Buy stacks")) {
                int s = findBiggestStackOption(m, n);
                if (s >= 0) click(mc, m, s, ClickType.PICKUP);
                delay = 2;
            } else if (title.contains("Buying")) {
                int s = findByItem(m, n, Items.CHEST);
                if (s < 0) s = findByName(m, n, "stack");
                if (s >= 0) click(mc, m, s, ClickType.PICKUP);
                delay = 2;
            } else if (title.contains("Mob Drops")) {
                int s = findByItem(m, n, Items.BONE);
                if (s >= 0) click(mc, m, s, ClickType.PICKUP);
                delay = 2;
            } else if (title.contains("Deliver Items")) {
                stuckWithBones = true; // leftovers go to the next order
                boolean room = false;
                for (int i = 0; i < n; i++) if (m.getSlot(i).getItem().isEmpty()) room = true;
                int moved = 0;
                for (int i = n; room && i < m.slots.size() && moved < 9; i++) {
                    if (m.getSlot(i).getItem().is(Items.BONE)) {
                        click(mc, m, i, ClickType.QUICK_MOVE);
                        moved++;
                    }
                }
                if (moved == 0) {
                    searched = true; // makes the no-screen branch wait for "Confirm Delivery"
                    p.closeContainer();
                    delay = 10;
                } else {
                    delay = 3;
                }
            } else if (title.contains("Confirm Delivery")) {
                int s = findByName(m, n, "confirm");
                if (s >= 0) click(mc, m, s, ClickType.PICKUP);
                delay = 20;
            } else if (title.contains("Orders")) {
                orders(mc, p, m, n, title);
            } else if (title.contains("Shop")) {
                int s = findByName(m, n, "mob drops");
                if (s >= 0) click(mc, m, s, ClickType.PICKUP);
                delay = 2;
            }
            return;
        }
        if (screen instanceof AbstractSignEditScreen sign) { handleSign(mc, sign); return; }
        if (screen instanceof AnvilScreen anvil) { handleAnvil(mc, anvil); return; }
        if (screen != null && !(screen instanceof PauseScreen)) return;

        if (searched && ++idleTicks < 40) return;
        idleTicks = 0;
        searched = false;
        waits = pageHops = 0;
        if (countBones(p) == 0) stuckWithBones = false;
        p.connection.sendCommand(inventoryFull(p) || (stuckWithBones && countBones(p) > 0) ? "orders" : "shop");
        delay = 6;
    }

    private void orders(Minecraft mc, LocalPlayer p, AbstractContainerMenu m, int n, String title) {
        if (!searched) {
            int s = findByName(m, n, "search");
            if (s >= 0) {
                click(mc, m, s, ClickType.PICKUP);
                searched = true;
                waits = 0;
                delay = 20; // give the server time to open the text input
            } else {
                delay = 4;
            }
            return;
        }

        // Look only above the button row, and make sure the page is loaded and really filtered.
        int items = 0, boneItems = 0;
        for (int i = 0; i < n - 9; i++) {
            ItemStack st = m.getSlot(i).getItem();
            if (st.isEmpty()) continue;
            items++;
            if (st.is(Items.BONE) || st.is(Items.BONE_BLOCK) || st.is(Items.BONE_MEAL)) boneItems++;
        }
        if (items == 0 || boneItems * 2 < items) {
            if (++waits < 30) { delay = 2; return; }
            waits = pageHops = 0;
            if (items > 0) searched = false;      // filter lost (e.g. after refresh): search again
            else refresh(mc, p, m, n);            // no bone orders right now
            return;
        }
        waits = 0;

        int order = findGoodOrder(mc, m, n - 9);
        if (order >= 0) {
            pageHops = 0;
            click(mc, m, order, ClickType.PICKUP);
            delay = 10;
            return;
        }

        Matcher page = PAGE.matcher(title);
        boolean morePages = !page.find() || Integer.parseInt(page.group(1)) < Integer.parseInt(page.group(2));
        int next = findByName(m, n, "next");
        if (morePages && pageHops < 3 && next >= 0) {
            pageHops++;
            click(mc, m, next, ClickType.PICKUP);
            delay = 10;
        } else {
            pageHops = 0;
            refresh(mc, p, m, n); // nothing between MIN_PRICE and MAX_PRICE
        }
    }

    private void refresh(Minecraft mc, LocalPlayer p, AbstractContainerMenu m, int n) {
        int s = findByName(m, n, "refresh");
        if (s >= 0) {
            click(mc, m, s, ClickType.PICKUP);
        } else {
            searched = false;
            p.closeContainer();
        }
        delay = 30;
    }

    /** Finds a private field by its type, because field names are obfuscated in 1.21.11. */
    private static Field fieldOfType(Class<?> owner, Class<?> type) throws NoSuchFieldException {
        for (Field f : owner.getDeclaredFields()) {
            if (f.getType() == type) {
                f.setAccessible(true);
                return f;
            }
        }
        throw new NoSuchFieldException(type.getName() + " in " + owner.getName());
    }

    private void handleSign(Minecraft mc, AbstractSignEditScreen sign) {
        try {
            Field f = fieldOfType(AbstractSignEditScreen.class, String[].class);
            String[] lines = (String[]) f.get(sign);
            lines[0] = "bone";
            for (int i = 1; i < lines.length; i++) lines[i] = "";
        } catch (Throwable t) {
            if (!warned) { say(mc, "Sign error: " + t); warned = true; }
        }
        sign.onClose();
        idleTicks = 0;
        delay = 14;
    }

    private void handleAnvil(Minecraft mc, AnvilScreen anvil) {
        try {
            Field f = fieldOfType(AnvilScreen.class, EditBox.class);
            EditBox box = (EditBox) f.get(anvil);
            if (anvilStage == 0) {
                box.setValue("bone");
                anvilStage = 1;
                delay = 3;
                return;
            }
            anvilStage = 0;
            click(mc, anvil.getMenu(), 2, ClickType.PICKUP);
            idleTicks = 0;
            delay = 14;
        } catch (Throwable t) {
            if (!warned) { say(mc, "Anvil error: " + t); warned = true; }
            mc.player.closeContainer();
            delay = 20;
        }
    }

    private boolean inventoryFull(LocalPlayer p) {
        return p.getInventory().getFreeSlot() == -1;
    }

    private int countBones(LocalPlayer p) {
        int c = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (st.is(Items.BONE)) c += st.getCount();
        }
        return c;
    }

    /** Lower-case text with "small caps" server fonts turned back into normal letters. */
    static String plain(String s) {
        String small = "ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘǫʀꜱᴛᴜᴠᴡʏᴢ";
        String normal = "abcdefghijklmnopqrstuvwyz";
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) {
            int i = small.indexOf(c);
            b.append(i >= 0 ? normal.charAt(i) : Character.toLowerCase(c));
        }
        return b.toString();
    }

    private int findBiggestStackOption(AbstractContainerMenu m, int n) {
        Pattern pat = Pattern.compile("(\\d+)\\s*stack");
        int best = -1, bestCount = -1;
        for (int i = 0; i < n; i++) {
            ItemStack st = m.getSlot(i).getItem();
            if (st.isEmpty()) continue;
            Matcher x = pat.matcher(plain(st.getHoverName().getString()));
            if (x.find() && Integer.parseInt(x.group(1)) > bestCount) {
                bestCount = Integer.parseInt(x.group(1));
                best = i;
            }
        }
        return best;
    }

    private int findByItem(AbstractContainerMenu m, int n, Item item) {
        for (int i = 0; i < n; i++) if (m.getSlot(i).getItem().is(item)) return i;
        return -1;
    }

    private int findByName(AbstractContainerMenu m, int n, String name) {
        for (int i = 0; i < n; i++) {
            ItemStack st = m.getSlot(i).getItem();
            if (!st.isEmpty() && plain(st.getHoverName().getString()).contains(name)) return i;
        }
        return -1;
    }

    private int findGoodOrder(Minecraft mc, AbstractContainerMenu m, int n) {
        int best = -1;
        double bestPrice = -1;
        for (int i = 0; i < n; i++) {
            ItemStack st = m.getSlot(i).getItem();
            if (st.isEmpty() || !st.is(Items.BONE)) continue;
            StringBuilder b = new StringBuilder();
            for (Component line : st.getTooltipLines(Item.TooltipContext.EMPTY, mc.player, TooltipFlag.NORMAL)) {
                b.append(line.getString()).append('\n');
            }
            Matcher x = PRICE.matcher(plain(b.toString()));
            if (!x.find()) {
                if (!reported) { say(mc, "Price not readable. Order text:\n" + b); reported = true; }
                continue;
            }
            int g = x.group(1) != null ? 1 : 3;
            double price;
            try {
                price = Double.parseDouble(x.group(g).replace(",", ""));
            } catch (NumberFormatException e) {
                continue;
            }
            switch (x.group(g + 1)) {
                case "k" -> price *= 1e3;
                case "m" -> price *= 1e6;
                case "b" -> price *= 1e9;
                default -> { }
            }
            if (price >= MIN_PRICE && price <= MAX_PRICE && price > bestPrice) {
                bestPrice = price;
                best = i;
            }
        }
        return best;
    }
}
