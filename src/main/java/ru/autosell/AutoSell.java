package ru.autosell;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class AutoSell implements ClientModInitializer {
    // настройки
    private static final int PRICE_MIN = 145000; // цена выбирается случайно
    private static final int PRICE_MAX = 149999; // от PRICE_MIN до PRICE_MAX
    private static final int DELAY_MIN = 3;      // пауза между продажами, секунды
    private static final int DELAY_MAX = 10;
    private static final int SALES = 5;        // сколько лотов выставлять
    private static final int IN_HUB = 40;      // секунд сидеть в хабе
    private static final String SERVER = "an216"; // команда возврата на анархию
    private static final int AFTER_JOIN = 10;  // секунд после захода до /ah
    private static final int BUTTON_SLOT = 46; // кнопка в окне /ah
    private static final int CLICKS = 5;       // сколько лотов снимать
    private static final int SECOND = 20;      // тиков в секунде
    private static final int LETTER = 2;       // тиков на одну букву

    private interface Action { boolean run(Minecraft mc); }           // false = остановиться
    private record Step(Action action, int ticks, boolean inMenu) { }

    private final List<Step> steps = new ArrayList<>();
    private boolean active;
    private boolean loop;
    private int index;
    private int timer;
    private int relistStart; // шаг, с которого начинается снятие лотов
    private int ahTries;     // сколько раз повторяли /ah

    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
            literal("autosell")
                .executes(c -> start(true))
                .then(literal("once").executes(c -> start(false)))
                .then(literal("loop").executes(c -> start(true)))
                .then(literal("stop").executes(c -> { stop("остановлено"); return 1; }))));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void buildScript() {
        steps.clear();
        // хотбар 1
        add(mc -> { mc.player.getInventory().setSelectedSlot(0); return true; }, 0, false);
        for (int i = 0; i < SALES; i++) {
            add(this::equipBottle, 1, false);
            String command = "/ah sell " + random(PRICE_MIN, PRICE_MAX);
            // вся пауза 3-10 сек, из неё вычитаем взятие пузырька и набор текста
            int pause = random(DELAY_MIN * SECOND, DELAY_MAX * SECOND)
                    - SECOND - command.length() * LETTER;
            // после последней продажи сразу идём в /hub
            typeCommand(command, i == SALES - 1 ? SECOND : pause);
        }
        // хаб, возврат на анархию и снятие лотов
        relistStart = steps.size();
        add(mc -> { mc.player.connection.sendCommand("hub"); return true; }, IN_HUB, false);
        add(mc -> { mc.player.connection.sendCommand(SERVER); return true; }, AFTER_JOIN, false);
        int ahStep = steps.size();
        add(mc -> { mc.player.connection.sendCommand("ah"); return true; }, 2, false);
        // окно не открылось (рано после захода): пишем /ah ещё раз
        add(mc -> {
            if (mc.player.containerMenu != mc.player.inventoryMenu) {
                ahTries = 0;
            } else if (++ahTries < 30) {
                index = ahStep - 1;
            }
            return true; // после 30 попыток следующий шаг остановит мод
        }, 0, true);
        add(mc -> click(mc, BUTTON_SLOT), 5, true);
        for (int i = 0; i < CLICKS; i++) {
            add(mc -> click(mc, 0), 1, true);
        }
        add(mc -> { mc.player.closeContainer(); return true; }, 1, true);
    }

    private void add(Action action, int seconds, boolean inMenu) {
        steps.add(new Step(action, seconds * SECOND, inMenu));
    }

    // открывает чат, набирает текст по букве и отправляет
    private void typeCommand(String text, int pause) {
        for (int i = 1; i <= text.length(); i++) {
            String part = text.substring(0, i);
            boolean first = i == 1;
            steps.add(new Step(mc -> {
                if (!first && !(mc.screen instanceof ChatScreen)) return chatClosed();
                mc.setScreen(new ChatScreen(part, false));
                return true;
            }, LETTER, first ? false : true));
        }
        steps.add(new Step(mc -> {
            if (!(mc.screen instanceof ChatScreen)) return chatClosed();
            mc.player.connection.sendCommand(text.substring(1));
            mc.setScreen(null);
            return true;
        }, pause, true));
    }

    private static int random(int min, int max) {
        return ThreadLocalRandom.current().nextInt(min, max + 1);
    }

    private boolean chatClosed() {
        say("чат закрыт, остановлено");
        return false;
    }

    private static boolean hasBottle(Minecraft mc) {
        for (int i = 0; i < 36; i++) {
            if (mc.player.getInventory().getItem(i).is(Items.EXPERIENCE_BOTTLE)) return true;
        }
        return false;
    }

    private boolean equipBottle(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player.getInventory().getItem(0).is(Items.EXPERIENCE_BOTTLE)) return true;
        for (int i = 1; i < 36; i++) {
            ItemStack stack = player.getInventory().getItem(i);
            if (!stack.is(Items.EXPERIENCE_BOTTLE)) continue;
            int menuSlot = i < 9 ? 36 + i : i;
            // меняем местами найденный стак и первый слот хотбара
            mc.gameMode.handleInventoryMouseClick(
                    player.inventoryMenu.containerId, menuSlot, 0, ClickType.SWAP, player);
            return true;
        }
        // пузырьки кончились: пропускаем остальные продажи и переходим к ожиданию
        index = relistStart - 1;
        return true;
    }

    private boolean click(Minecraft mc, int slot) {
        LocalPlayer player = mc.player;
        if (player.containerMenu == player.inventoryMenu || slot >= player.containerMenu.slots.size()) {
            say("окно аукциона не открыто");
            return false;
        }
        mc.gameMode.handleInventoryMouseClick(
                player.containerMenu.containerId, slot, 0, ClickType.PICKUP, player);
        return true;
    }

    private int start(boolean repeat) {
        loop = repeat;
        buildScript(); // новые цены и паузы
        ahTries = 0;
        index = 0;
        timer = 20;
        active = true;
        say("старт" + (repeat ? " по кругу. Стоп: /autosell stop" : ""));
        return 1;
    }

    private void tick(Minecraft mc) {
        // вышли с сервера совсем (не переход между /hub и анархией)
        if (mc.screen instanceof DisconnectedScreen || mc.screen instanceof TitleScreen
                || mc.screen instanceof JoinMultiplayerScreen) active = false;
        if (!active || mc.player == null || mc.gameMode == null) return;
        Step step = steps.get(index);
        // пока открыт чат или инвентарь, продажа стоит на паузе
        if (!step.inMenu() && mc.screen != null) return;
        // пузырьки кончились: не досиживаем паузу между продажами
        if (index > 1 && index < relistStart && timer > SECOND && !hasBottle(mc)) timer = SECOND;
        if (--timer > 0) return;

        if (!step.action().run(mc)) {
            active = false;
            return;
        }
        timer = Math.max(1, step.ticks());
        if (++index < steps.size()) return;
        index = 0;
        if (loop) buildScript();
        else stop("готово");
    }

    private void stop(String reason) {
        active = false;
        say(reason);
    }

    private void say(String text) {
        LocalPlayer player = Minecraft.getInstance().player;
        if (player != null) player.displayClientMessage(Component.literal("[AutoSell] " + text), false);
    }
}
