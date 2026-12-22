package dev.volytone.gui;

import dev.volytone.modules.Volytone;
import meteordevelopment.meteorclient.gui.GuiTheme;
import meteordevelopment.meteorclient.gui.tabs.Tab;
import meteordevelopment.meteorclient.gui.tabs.TabScreen;
import meteordevelopment.meteorclient.gui.tabs.Tabs;
import meteordevelopment.meteorclient.gui.tabs.WindowTabScreen;
import meteordevelopment.meteorclient.gui.widgets.input.WTextBox;
import net.minecraft.client.gui.screen.Screen;

import java.util.List;

/**
 * Volytone's own tab in Meteor's top bar, right after Baritone: whether it is flying and its settings (it is started only
 * with .vgoto or from the World Map).
 */
public class VolytoneTab extends Tab {
    public VolytoneTab() {
        super("Volytone");
    }

    /** Adds the tab right after Baritone's (Meteor's own tabs are all there by now; at the end if there is no Baritone tab). */
    public static void register() {
        VolytoneTab tab = new VolytoneTab();
        Tabs.add(tab);
        List<Tab> tabs = Tabs.get();
        tabs.remove(tab);
        int at = tabs.size();
        for (int i = 0; i < tabs.size(); i++) if (tabs.get(i).getClass().getSimpleName().equals("PathManagerTab")) at = i + 1;
        tabs.add(at, tab);
    }

    @Override
    public TabScreen createScreen(GuiTheme theme) {
        return new VolytoneScreen(theme, this);
    }

    @Override
    public boolean isScreen(Screen screen) {
        return screen instanceof VolytoneScreen;
    }

    private static final class VolytoneScreen extends WindowTabScreen {
        private final Volytone module = Volytone.get();

        VolytoneScreen(GuiTheme theme, Tab tab) {
            super(theme, tab);
            if (module != null) module.settings.onActivated();
        }

        @Override
        public void initWidgets() {
            if (module == null) {
                add(theme.label("Volytone isn't loaded."));
                return;
            }
            // Like Meteor's Baritone tab: a search box over the settings, and only the settings below it are rebuilt.
            WTextBox filter = theme.textBox("");
            filter.action = () -> {
                clear();
                head(filter);
                add(theme.settings(module.settings, filter.get().trim())).expandX();
            };
            head(filter);
            filter.setFocused(true);
            add(theme.settings(module.settings)).expandX();
        }

        private void head(WTextBox filter) {
            add(theme.label(module.isActive() ? "Flying (.vgoto pause to pause, .vgoto stop to stop)."
                : dev.volytone.Pause.paused() != null ? "Paused (.vgoto resume to carry on, .vgoto stop to forget it)." : "Not flying.")).expandX();
            add(theme.label("Start it with .vgoto x z (land) or .vgoto x y z (hover), or right-click on the World Map.")).expandX();
            add(filter).minWidth(400).expandX();
        }
    }
}
