package dev.nacre;

import dev.nacre.VisualProfile.Control;
import dev.nacre.VisualProfile.Feature;
import dev.nacre.VisualProfile.Group;
import dev.nacre.VisualProfile.Quality;
import dev.nacre.VisualProfile.Style;
import dev.nacre.metal.Labels;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.apache.commons.io.function.IORunnable;

public final class VisualScreen extends Screen {
    private static final int PANEL_HEIGHT = 208;
    private static final int PER_PAGE = 8;
    private static final Feature[] FEATURES = Feature.values();
    private static final int PAGES = Math.ceilDiv(FEATURES.length, PER_PAGE);
    private final Screen parent;
    private final VisualProfile original = VisualOptions.current();
    private VisualProfile draft = original;
    private Group group = Group.SKY;
    private boolean viewing, committed;
    private int left, top, span, page;
    private String name = "";
    private Component status;
    private boolean error;
    private Component layers;

    private VisualScreen(Screen parent) {
        super(text("title"));
        this.parent = parent;
    }

    public static void open(Screen parent) {
        Minecraft.getInstance().gui.setScreen(new VisualScreen(parent));
    }

    private static Component text(String key) {
        return Labels.text("nacre.visual." + key);
    }

    private static Component label(Enum<?> entry) {
        return text(entry.name().toLowerCase(Locale.ROOT));
    }

    private void preview(VisualProfile profile) {
        if (!draft.equals(profile)) {
            draft = profile;
            VisualOptions.preview(profile);
        }
        status = null;
    }

    private void change(VisualProfile profile) {
        preview(profile);
        rebuildWidgets();
    }

    private void attempt(String failed, IORunnable action) {
        try {
            action.run();
        } catch (IOException | IllegalArgumentException failure) {
            status(failure instanceof FileAlreadyExistsException ? "duplicate" : failed, true);
        }
    }

    private Button button(int column, int columns, int row, Component caption, Runnable action) {
        int start = (span + 4) * column / columns;
        int end = (span + 4) * (column + 1) / columns;
        return addRenderableWidget(Button.builder(caption, ignored -> action.run())
                .bounds(left + start, top + row, end - start - 4, 20).build());
    }

    @Override
    protected void init() {
        span = Math.min(424, width - 24);
        left = (width - span) / 2;
        top = (height - PANEL_HEIGHT) / 2;
        if (viewing) {
            addRenderableWidget(Button.builder(CommonComponents.GUI_BACK, ignored -> toggleView())
                    .bounds(width / 2 - 45, height - 27, 90, 20).build());
            return;
        }
        int half = (span - 4) / 2;
        addRenderableWidget(CycleButton.builder(VisualScreen::label, draft.quality()).withValues(Quality.values())
                .create(left, top + 23, half, 20, text("quality.label"), (button, choice) -> change(draft.selectPreset(choice))));
        var styles = addRenderableWidget(CycleButton.builder(VisualScreen::label, draft.style()).withValues(Style.values())
                .create(left + half + 4, top + 23, half, 20, text("style"), (button, choice) -> change(draft.withStyle(choice))));
        styles.setTooltip(Tooltip.create(text("style.tip")));
        var groups = Group.values();
        for (Group tab : groups) {
            button(tab.ordinal(), groups.length + 1, 63, label(tab), () -> select(tab)).active = group != tab;
        }
        button(groups.length, groups.length + 1, 63, text("presets"), () -> select(null)).active = group != null;
        if (group == null) {
            presetControls(half);
        } else if (group == Group.ADVANCED) {
            button(0, 4, 43, Component.literal("◀"), () -> turn(-1)).active = page > 0;
            button(3, 4, 43, Component.literal("▶"), () -> turn(1)).active = page + 1 < PAGES;
            for (int index = 0; index < PER_PAGE && page * PER_PAGE + index < FEATURES.length; index++) {
                Feature feature = FEATURES[page * PER_PAGE + index];
                var caption = draft.suspended(feature) ? label(feature).copy().append(" · ").append(text("suspended"))
                        : CommonComponents.optionStatus(label(feature), draft.advanced().contains(feature));
                button(index % 2, 2, 89 + 23 * (index / 2), caption, () -> change(draft.toggle(feature)))
                        .setTooltip(Tooltip.create(text(feature.name().toLowerCase(Locale.ROOT) + ".tip")));
            }
            button(0, 4, 182, text("reset.advanced"), () -> change(draft.resetAdvanced()));
        } else {
            int index = 0;
            for (Control control : Control.values()) {
                if (control.group != group) continue;
                addRenderableWidget(new Adjustment(left + (index % 2) * (half + 4), top + 94 + (index / 2) * 26, half, control));
                index++;
            }
            button(0, 2, 149, text("reset.group"), () -> {
                for (Control control : Control.values()) {
                    if (control.group == group) preview(draft.adjust(control, draft.style().value(control)));
                }
                rebuildWidgets();
            });
            button(1, 2, 149, text("reset.style"), () -> change(draft.withStyle(draft.style())));
        }
        int actions = group == Group.ADVANCED ? 4 : 3;
        button(actions - 3, actions, 182, CommonComponents.GUI_CANCEL, this::onClose);
        button(actions - 2, actions, 182, text("view"), this::toggleView).active = minecraft.level != null;
        button(actions - 1, actions, 182, CommonComponents.GUI_DONE, this::apply);
    }

    private void select(Group next) {
        group = next;
        status = null;
        rebuildWidgets();
    }

    private void turn(int pages) {
        page += pages;
        rebuildWidgets();
    }

    private void toggleView() {
        viewing = !viewing;
        rebuildWidgets();
    }

    private void presetControls(int half) {
        layers = draft.images().isEmpty() ? text("drop") : Component.literal(String.join("  ·  ",
                draft.images().keySet().stream().sorted().map(layer -> layer.name().toLowerCase(Locale.ROOT) + ".png").toList()));
        var input = addRenderableWidget(new EditBox(font, left, top + 94, half, 20, text("name")));
        input.setMaxLength(48);
        input.setValue(name);
        input.setHint(text("name"));
        input.setResponder(value -> name = value);
        button(1, 2, 94, text("export"), () -> attempt("save.error", () -> {
            VisualOptions.presets.export(name.strip(), draft);
            status("saved", false);
            rebuildWidgets();
        })).setTooltip(Tooltip.create(text("files.tip")));
        List<String> names = List.of();
        try {
            names = VisualOptions.presets.names();
        } catch (IOException failure) {
            status("load.error", true);
        }
        if (names.isEmpty()) {
            button(0, 2, 120, text("empty"), () -> {}).active = false;
            button(1, 2, 120, text("import"), () -> {}).active = false;
        } else {
            var selected = names.contains(name.strip()) ? name.strip() : names.getFirst();
            var files = addRenderableWidget(CycleButton.builder(Component::literal, selected).withValues(names)
                    .displayOnlyValue().create(left, top + 120, half, 20, text("presets")));
            button(1, 2, 120, text("import"), () -> attempt("load.error", () -> {
                preview(VisualOptions.presets.load(files.getValue()));
                name = files.getValue();
                loaded();
            })).setTooltip(Tooltip.create(text("files.tip")));
        }
        button(0, 2, 146, text("copy"), () -> {
            minecraft.keyboardHandler.setClipboard(VisualPresets.encode(draft));
            status("copied", false);
        });
        button(1, 2, 146, text("paste"), () -> attempt("load.error", () -> {
            preview(VisualPresets.decode(minecraft.keyboardHandler.getClipboard()));
            loaded();
        }));
    }

    @Override
    public void onFilesDrop(List<Path> paths) {
        attempt("image.error", () -> {
            var selection = draft;
            for (var path : paths) selection = VisualPresets.drop(selection, path);
            preview(selection);
            group = null;
            viewing = false;
            loaded();
        });
    }

    private void loaded() {
        status("loaded", false);
        rebuildWidgets();
    }

    private void status(String key, boolean failed) {
        status = text(key);
        error = failed;
    }

    private void apply() {
        attempt("save.error", () -> {
            VisualOptions.presets.save(draft);
            committed = true;
            minecraft.gui.setScreen(parent);
        });
    }

    @Override
    public void onClose() {
        if (viewing) toggleView();
        else minecraft.gui.setScreen(parent);
    }

    @Override
    public void removed() {
        if (!committed) VisualOptions.preview(original);
        super.removed();
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics) {
        if (minecraft.level == null) super.extractBackground(graphics);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics) {
        if (!viewing) {
            graphics.fill(left - 8, top - 4, left + span + 8, top + PANEL_HEIGHT + 2, 0xe3101922);
            graphics.fill(left - 8, top - 4, left + span + 8, top - 3, 0xff8bded8);
            graphics.centeredText(font, title, width / 2, top + 6, 0xffc1f5ef);
            var caption = status != null ? status : group == null ? text("location") : group == Group.ADVANCED
                    ? label(group).copy().append("  " + (page + 1) + " / " + PAGES)
                    : text(draft.quality().name().toLowerCase(Locale.ROOT) + ".tip");
            graphics.centeredText(font, caption, width / 2, top + 49, status != null && error ? 0xffffa083 : 0xffb6cbd9);
            if (group == null) graphics.centeredText(font, layers, width / 2, top + 169, 0xffb6cbd9);
            int index = group == null ? Group.values().length : group.ordinal();
            int count = Group.values().length + 1;
            graphics.fill(left + (span + 4) * index / count, top + 83,
                    left + (span + 4) * (index + 1) / count - 4, top + 85, 0xff8bded8);
        }
        super.extractRenderState(graphics);
    }

    private final class Adjustment extends AbstractSliderButton {
        private final Control control;

        Adjustment(int left, int top, int width, Control control) {
            super(left, top, width, 20, Component.empty(), draft.value(control) / 200.0);
            this.control = control;
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            setMessage(label(control).copy().append("  " + Math.round(value * 200) + "%"));
        }

        @Override
        protected void applyValue() {
            preview(draft.adjust(control, (int) Math.round(value * 200)));
        }
    }
}
