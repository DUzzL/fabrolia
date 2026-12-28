package com.axalotl.fabrolia.common.save;

import com.mojang.serialization.Codec;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentContents;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.contents.NbtContents;
import net.minecraft.network.chat.contents.ObjectContents;
import net.minecraft.network.chat.contents.SelectorContents;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.chat.numbers.BlankFormat;
import net.minecraft.network.chat.numbers.FixedFormat;
import net.minecraft.network.chat.numbers.NumberFormat;
import net.minecraft.network.chat.numbers.NumberFormatTypes;
import net.minecraft.network.chat.numbers.StyledFormat;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.ScoreboardSaveData;

/** Copies the mutable leaves of the already packed scoreboard before its codec runs on the writer. */
final class ScoreboardSnapshot {
    private final RegistryOps<Tag> ops;
    private final IdentityHashMap<Component, Component> text = new IdentityHashMap<>();

    private ScoreboardSnapshot(RegistryOps<Tag> ops) {
        this.ops = ops;
    }

    static ScoreboardSaveData.Packed detach(ScoreboardSaveData.Packed packed, RegistryOps<Tag> ops) {
        if (packed.objectives().isEmpty() && packed.scores().isEmpty() && packed.teams().isEmpty()) return packed;
        var snapshot = new ScoreboardSnapshot(ops);
        var objectives = changed(packed.objectives(), snapshot::objective);
        var scores = changed(packed.scores(), snapshot::score);
        var teams = changed(packed.teams(), snapshot::team);
        if (objectives == packed.objectives() && scores == packed.scores() && teams == packed.teams()) return packed;
        return new ScoreboardSaveData.Packed(objectives, scores, packed.displaySlots(), teams);
    }

    private Objective.Packed objective(Objective.Packed value) {
        var name = component(value.displayName());
        var format = mapped(value.numberFormat(), this::format);
        if (name == value.displayName() && format == value.numberFormat()) return value;
        return new Objective.Packed(value.name(), value.criteria(), name, value.renderType(), value.displayAutoUpdate(), format);
    }

    private Scoreboard.PackedScore score(Scoreboard.PackedScore value) {
        var score = value.score();
        if (score.display().isEmpty() && score.numberFormat().isEmpty()) return value;
        var display = mapped(score.display(), this::component);
        var format = mapped(score.numberFormat(), this::format);
        if (display == score.display() && format == score.numberFormat()) return value;
        return new Scoreboard.PackedScore(value.owner(), value.objective(),
                new Score.Packed(score.value(), score.locked(), display, format));
    }

    private PlayerTeam.Packed team(PlayerTeam.Packed value) {
        var display = mapped(value.displayName(), this::component);
        var prefix = component(value.memberNamePrefix());
        var suffix = component(value.memberNameSuffix());
        if (display == value.displayName() && prefix == value.memberNamePrefix() && suffix == value.memberNameSuffix()) {
            return value;
        }
        return new PlayerTeam.Packed(value.name(), display, value.color(), value.allowFriendlyFire(),
                value.seeFriendlyInvisibles(), prefix, suffix, value.nameTagVisibility(),
                value.deathMessageVisibility(), value.collisionRule(), value.players());
    }

    private NumberFormat format(NumberFormat value) {
        if (value instanceof FixedFormat fixed) {
            var content = component(fixed.value());
            return content == fixed.value() ? fixed : new FixedFormat(content);
        }
        if (value instanceof StyledFormat styled) {
            var style = style(styled.style());
            return style == styled.style() ? styled : new StyledFormat(style);
        }
        if (value instanceof BlankFormat) return value;
        return detachValue(NumberFormatTypes.CODEC, value);
    }

    private Component component(Component value) {
        var previous = text.get(value);
        if (previous != null) return previous;
        var contents = contents(value.getContents());
        var style = style(value.getStyle());
        var siblings = value.getSiblings();
        if (!(value instanceof MutableComponent)) {
            var detached = changed(siblings, this::component);
            if (contents == value.getContents() && style == value.getStyle() && detached == siblings) return value;
            var result = MutableComponent.create(contents).setStyle(style);
            result.getSiblings().addAll(detached);
            text.put(value, result);
            return result;
        }
        var result = MutableComponent.create(contents).setStyle(style);
        text.put(value, result);
        for (var sibling : siblings) result.append(component(sibling));
        return result;
    }

    private ComponentContents contents(ComponentContents value) {
        return switch (value) {
            case TranslatableContents t -> {
                var args = t.getArgs();
                if (args.length == 0) yield value;
                args = args.clone();
                for (int i = 0; i < args.length; i++) {
                    if (args[i] instanceof Component component) args[i] = component(component);
                }
                yield new TranslatableContents(t.getKey(), t.getFallback(), args);
            }
            case SelectorContents s -> {
                var separator = mapped(s.separator(), this::component);
                yield separator == s.separator() ? s : new SelectorContents(s.selector(), separator);
            }
            case NbtContents n -> {
                var separator = mapped(n.separator(), this::component);
                yield separator == n.separator() ? n : new NbtContents(n.nbtPath(), n.interpreting(), n.plain(), separator, n.dataSource());
            }
            case ObjectContents o -> {
                var fallback = mapped(o.fallback(), this::component);
                yield fallback == o.fallback() ? o : new ObjectContents(o.contents(), fallback);
            }
            default -> value;
        };
    }

    private Style style(Style value) {
        var click = value.getClickEvent();
        var detachedClick = switch (click) {
            case ClickEvent.Custom custom -> {
                var payload = mapped(custom.payload(), Tag::copy);
                yield payload == custom.payload() ? click : new ClickEvent.Custom(custom.id(), payload);
            }
            case ClickEvent.ShowDialog dialog when dialog.dialog().unwrapKey().isEmpty() ->
                    detachValue(ClickEvent.CODEC, dialog);
            case null, default -> click;
        };
        var hover = value.getHoverEvent();
        var detachedHover = switch (hover) {
            case HoverEvent.ShowText tooltip -> {
                var text = component(tooltip.value());
                yield text == tooltip.value() ? hover : new HoverEvent.ShowText(text);
            }
            case HoverEvent.ShowEntity tooltip -> {
                var entity = tooltip.entity();
                var name = mapped(entity.name, this::component);
                yield name == entity.name ? hover
                        : new HoverEvent.ShowEntity(new HoverEvent.EntityTooltipInfo(entity.type, entity.uuid, name));
            }
            case HoverEvent.ShowItem tooltip when !tooltip.item().components().isEmpty() ->
                    new HoverEvent.ShowItem(detachValue(ItemStackTemplate.CODEC, tooltip.item()));
            case null, default -> hover;
        };
        // Style would otherwise return this for an equal event, keeping the old mutable payload.
        if (click != detachedClick) value = value.withClickEvent(null).withClickEvent(detachedClick);
        return hover == detachedHover ? value : value.withHoverEvent(null).withHoverEvent(detachedHover);
    }

    // Registry-owned payloads can contain mutable values not exposed by the scoreboard's types.
    private <T> T detachValue(Codec<T> codec, T value) {
        var data = codec.encodeStart(ops, value).getOrThrow();
        return codec.parse(ops, data).getOrThrow();
    }

    private static <T> Optional<T> mapped(Optional<T> value, UnaryOperator<T> copy) {
        if (value.isEmpty()) return value;
        T original = value.orElseThrow();
        T detached = copy.apply(original);
        return detached == original ? value : Optional.of(detached);
    }

    private static <T> List<T> changed(List<T> values, UnaryOperator<T> copy) {
        ArrayList<T> result = null;
        int i = 0;
        for (T value : values) {
            T detached = copy.apply(value);
            if (value != detached) {
                if (result == null) result = new ArrayList<>(values);
                result.set(i, detached);
            }
            i++;
        }
        return result == null ? values : result;
    }
}
