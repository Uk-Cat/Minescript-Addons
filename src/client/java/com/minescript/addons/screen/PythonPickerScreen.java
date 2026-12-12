package com.minescript.addons.screen;

import com.minescript.addons.manager.PythonDetector;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * Manual Python interpreter picker. Lists detected interpreters (best first);
 * selecting one writes it to Minescript's config.txt via {@link PythonDetector}.
 * The automatic launch-time detection is unchanged and remains toggleable in Settings.
 */
public class PythonPickerScreen extends Screen {
    private static final int MAX_SHOWN = 8;

    private final Screen parent;
    private String status = "Searching for Python installations\u2026";
    private List<PythonDetector.Candidate> candidates = List.of();
    private boolean started = false;
    private boolean loading = true;

    public PythonPickerScreen(Screen parent) {
        super(Component.literal("Choose Python interpreter"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        super.init();
        clearWidgets();
        int centerX = width / 2;

        addRenderableWidget(Button.builder(
            Component.translatable("text.minescript-addons.back"),
            btn -> onClose()
        ).bounds(width - 70, 8, 60, 20).build());

        if (!loading) {
            int y = 60;
            int shown = Math.min(candidates.size(), MAX_SHOWN);
            for (int i = 0; i < shown; i++) {
                PythonDetector.Candidate c = candidates.get(i);
                String label = c.version() + "  " + c.path();
                label = shorten(label, 290);
                addRenderableWidget(Button.builder(
                    Component.literal(label),
                    btn -> apply(c)
                ).bounds(centerX - 150, y, 300, 20).build());
                y += 24;
            }
            if (candidates.isEmpty()) {
                status = "No Python installation found on this machine.";
            }
        }

        if (!started) {
            started = true;
            PythonDetector.discoverRankedAsync().whenComplete((list, error) -> {
                if (minecraft != null) {
                    minecraft.execute(() -> {
                        loading = false;
                        candidates = (list != null) ? list : List.of();
                        status = candidates.isEmpty()
                            ? "No Python installation found on this machine."
                            : "Select an interpreter:";
                        init();
                    });
                }
            });
        }
    }

    private void apply(PythonDetector.Candidate candidate) {
        status = "Setting python=" + candidate.path() + "\u2026";
        init();
        PythonDetector.applyCandidateAsync(candidate, candidates).whenComplete((result, error) -> {
            if (minecraft != null) {
                minecraft.execute(() -> {
                    if (error == null && result != null
                            && result.status() == PythonDetector.Status.UPDATED) {
                        status = "Python set to: " + result.selected();
                    } else {
                        status = "Failed to set Python: "
                            + (error != null ? error.getMessage()
                               : result != null ? result.message() : "unknown error");
                    }
                    init();
                });
            }
        });
    }

    private String shorten(String s, int maxWidthPx) {
        if (font == null || font.width(s) <= maxWidthPx || s.length() <= 12) return s;
        String head = s.substring(0, s.length() / 3);
        String tail = s.substring(s.length() - s.length() / 3);
        String shortened = head + "\u2026" + tail;
        while (!shortened.isEmpty() && font.width(shortened) > maxWidthPx && shortened.length() > 8) {
            tail = tail.substring(Math.min(1, tail.length()));
            shortened = head + "\u2026" + tail;
        }
        return shortened;
    }

    @Override
    public void render(GuiGraphics gui, int mouseX, int mouseY, float delta) {
        gui.fill(0, 0, width, height, 0xFF1A1A2E);
        gui.drawString(font, title, (width - font.width(title)) / 2, 12, 0xFFE0E0E0, false);
        gui.drawString(font, Component.literal(status), width / 2 - 150, 40, 0xFFA0A0A0, false);
        super.render(gui, mouseX, mouseY, delta);
    }

    @Override
    public void onClose() {
        minecraft.setScreen(parent);
    }
}
