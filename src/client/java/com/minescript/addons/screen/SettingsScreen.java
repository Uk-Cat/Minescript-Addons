package com.minescript.addons.screen;

import com.minescript.addons.config.ModConfig;
import com.minescript.addons.manager.PythonDetector;
import com.minescript.addons.manager.ScriptManager;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.lwjgl.util.tinyfd.TinyFileDialogs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

public class SettingsScreen extends Screen {
    private static final Logger LOGGER = LoggerFactory.getLogger("minescript-addons");
    private final Screen parent;
    private final ModConfig config;
    private final Runnable onRefresh;
    private String customPath;
    private int contentX = 0;
    private int labelY = 30;
    private int restoreLabelY = -1;

    protected SettingsScreen(Screen parent, ModConfig config, Runnable onRefresh) {
        super(Component.translatable("text.minescript-addons.settings_title"));
        this.parent = parent;
        this.config = config;
        this.onRefresh = onRefresh;
        this.customPath = config.getScriptFolder();
    }

    @Override
    protected void init() {
        super.init();
        clearWidgets();

        // Centered, height-aware layout: the whole content block (label -> restore button)
        // is centered vertically and toggle spacing compresses on short windows,
        // so nothing is cut off at small GUI heights. Width clamps to the window.
        int btnW = Math.min(300, Math.max(160, width - 16));
        contentX = (width - btnW) / 2;
        int step = Math.max(20, Math.min(24, (height - 168) / 5));
        int contentH = 138 + 5 * step;
        labelY = Math.max(30, (height - contentH) / 2);
        int folderY = labelY + 18;

        String displayPath = customPath.isEmpty() ? "minescript" : customPath;
        addRenderableWidget(Button.builder(
            Component.literal(displayPath),
            btn -> pickFolder()
        ).bounds(contentX, folderY, btnW - 80, 20).build());

        addRenderableWidget(Button.builder(
            Component.literal("Open"),
            btn -> openFolder(ScriptManager.getScriptFolder(customPath))
        ).bounds(contentX + btnW - 70, folderY, 70, 20).build());

        addRenderableWidget(Button.builder(
            Component.translatable("text.minescript-addons.back"),
            btn -> onClose()
        ).bounds(width - 70, 8, 60, 20).build());

        int toggleY = labelY + 68;
        addRenderableWidget(Button.builder(
            Component.translatable("text.minescript-addons.show_addons_button",
                config.isShowAddonsButton()
                    ? Component.translatable("text.minescript-addons.toggle_on")
                    : Component.translatable("text.minescript-addons.toggle_off")),
            btn -> {
                config.setShowAddonsButton(!config.isShowAddonsButton());
                init();
            }
        ).bounds(contentX, toggleY, btnW, 20).build());

        addRenderableWidget(Button.builder(
            Component.translatable("text.minescript-addons.show_folder_button",
                config.isShowFolderButton()
                    ? Component.translatable("text.minescript-addons.toggle_on")
                    : Component.translatable("text.minescript-addons.toggle_off")),
            btn -> {
                config.setShowFolderButton(!config.isShowFolderButton());
                init();
            }
        ).bounds(contentX, toggleY + step, btnW, 20).build());

        addRenderableWidget(Button.builder(
            Component.translatable("text.minescript-addons.show_add_repo_button",
                config.isShowAddRepoButton()
                    ? Component.translatable("text.minescript-addons.toggle_on")
                    : Component.translatable("text.minescript-addons.toggle_off")),
            btn -> {
                config.setShowAddRepoButton(!config.isShowAddRepoButton());
                init();
            }
        ).bounds(contentX, toggleY + 2 * step, btnW, 20).build());

        addRenderableWidget(Button.builder(
            Component.translatable("text.minescript-addons.auto_copy_to_clipboard",
                config.isAutoCopyToClipboard()
                    ? Component.translatable("text.minescript-addons.toggle_on")
                    : Component.translatable("text.minescript-addons.toggle_off")),
            btn -> {
                config.setAutoCopyToClipboard(!config.isAutoCopyToClipboard());
                init();
            }
        ).bounds(contentX, toggleY + 3 * step, btnW, 20).build());

        addRenderableWidget(Button.builder(
            Component.translatable("text.minescript-addons.auto_detect_python",
                config.isAutoDetectPython()
                    ? Component.translatable("text.minescript-addons.toggle_on")
                    : Component.translatable("text.minescript-addons.toggle_off")),
            btn -> {
                boolean enabled = !config.isAutoDetectPython();
                config.setAutoDetectPython(enabled);
                if (enabled) {
                    PythonDetector.fixIfNeededAsync(result -> {
                        if (minecraft != null) {
                            minecraft.execute(this::init);
                        }
                    });
                    init();
                } else {
                    init();
                }
            }
        ).bounds(contentX, toggleY + 4 * step, btnW, 20).build());

        addRenderableWidget(Button.builder(
            Component.literal("Choose Python interpreter\u2026"),
            btn -> {
                if (minecraft != null) {
                    minecraft.setScreen(new PythonPickerScreen(this));
                }
            }
        ).bounds(contentX, toggleY + 5 * step, btnW, 20).build());

        restoreLabelY = toggleY + 5 * step + 32;
        int restoreY = restoreLabelY + 18;

        addRenderableWidget(Button.builder(
            Component.translatable("text.minescript-addons.restore"),
            btn -> {
                btn.active = false;
                ModConfig.restoreCuratedRepos().whenComplete((repos, error) -> {
                    if (minecraft != null) {
                        minecraft.execute(this::init);
                    }
                });
            }
        ).bounds(contentX, restoreY, btnW, 20).build());
    }

    private void pickFolder() {
        String initialPath = customPath.isEmpty()
            ? ScriptManager.getScriptFolder("").toAbsolutePath().toString()
            : customPath;
        String result = TinyFileDialogs.tinyfd_selectFolderDialog("Select script install folder", initialPath);
        if (result != null) {
            customPath = result;
            config.setScriptFolder(customPath);
            init();
        }
    }

    private static void openFolder(Path folder) {
        try {
            String os = System.getProperty("os.name").toLowerCase();
            if (os.contains("win")) {
                Runtime.getRuntime().exec(new String[]{"explorer.exe", folder.toAbsolutePath().toString()});
            } else if (os.contains("mac")) {
                Runtime.getRuntime().exec(new String[]{"open", folder.toAbsolutePath().toString()});
            } else {
                Runtime.getRuntime().exec(new String[]{"xdg-open", folder.toAbsolutePath().toString()});
            }
        } catch (Exception e) {
            LOGGER.error("Failed to open folder: {}", e.getMessage());
        }
    }

    @Override
    public void render(GuiGraphics gui, int mouseX, int mouseY, float delta) {
        gui.fill(0, 0, width, height, 0xFF1A1A2E);

        gui.drawString(font, title, (width - font.width(title)) / 2, 12, 0xFFE0E0E0, false);

        gui.drawString(font, Component.translatable("text.minescript-addons.choose_location"),
            contentX, labelY, 0xFFA0A0A0, false);

        if (restoreLabelY >= 0) {
            gui.drawString(font, Component.translatable("text.minescript-addons.default_repos"),
                contentX, restoreLabelY, 0xFFA0A0A0, false);
        }

        super.render(gui, mouseX, mouseY, delta);
    }

    @Override
    public void onClose() {
        onRefresh.run();
        minecraft.setScreen(parent);
    }
}
