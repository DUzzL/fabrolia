package com.axalotl.fabrolia.common.save;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.TypedDataComponent;
import net.minecraft.nbt.CompoundTag;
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
import net.minecraft.network.chat.numbers.FixedFormat;
import net.minecraft.network.chat.numbers.NumberFormat;
import net.minecraft.network.chat.numbers.StyledFormat;
import net.minecraft.server.dialog.ActionButton;
import net.minecraft.server.dialog.CommonButtonData;
import net.minecraft.server.dialog.CommonDialogData;
import net.minecraft.server.dialog.ConfirmationDialog;
import net.minecraft.server.dialog.Dialog;
import net.minecraft.server.dialog.DialogListDialog;
import net.minecraft.server.dialog.Input;
import net.minecraft.server.dialog.MultiActionDialog;
import net.minecraft.server.dialog.NoticeDialog;
import net.minecraft.server.dialog.ServerLinksDialog;
import net.minecraft.server.dialog.action.CustomAll;
import net.minecraft.server.dialog.action.StaticAction;
import net.minecraft.server.dialog.body.ItemBody;
import net.minecraft.server.dialog.body.PlainMessage;
import net.minecraft.server.dialog.input.BooleanInput;
import net.minecraft.server.dialog.input.NumberRangeInput;
import net.minecraft.server.dialog.input.SingleOptionInput;
import net.minecraft.server.dialog.input.TextInput;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.component.ContainerComponent;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.UseRemainder;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.ScoreboardSaveData;

/** Copies the mutable leaves of the already packed scoreboard before its codec runs on the writer. */
final class ScoreboardSnapshot {
    private final IdentityHashMap<Component, Component> text = new IdentityHashMap<>();

    static ScoreboardSaveData.Packed detach(ScoreboardSaveData.Packed packed) {
        if (packed.objectives().isEmpty() && packed.scores().isEmpty() && packed.teams().isEmpty()) return packed;
        var snapshot = new ScoreboardSnapshot();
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
        return value;
    }

    private Component component(Component value) {
        var previous = text.get(value);
        if (previous != null) return previous;
        var result = MutableComponent.create(contents(value.getContents()));
        text.put(value, result);
        result.setStyle(style(value.getStyle()));
        for (var sibling : value.getSiblings()) result.append(component(sibling));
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

    private ClickEvent click(ClickEvent click) {
        return switch (click) {
            case ClickEvent.Custom custom -> {
                var payload = mapped(custom.payload(), Tag::copy);
                yield payload == custom.payload() ? click : new ClickEvent.Custom(custom.id(), payload);
            }
            case ClickEvent.ShowDialog dialog when dialog.dialog().unwrapKey().isEmpty() ->
                    new ClickEvent.ShowDialog(dialog(dialog.dialog()));
            case null, default -> click;
        };
    }

    private Style style(Style value) {
        var click = value.getClickEvent();
        var detachedClick = click(click);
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
                    new HoverEvent.ShowItem(item(tooltip.item()));
            case null, default -> hover;
        };
        // Style would otherwise return this for an equal event, keeping the old mutable payload.
        if (click != detachedClick) value = value.withClickEvent(null).withClickEvent(detachedClick);
        return hover == detachedHover ? value : value.withHoverEvent(null).withHoverEvent(detachedHover);
    }

    private ItemStackTemplate item(ItemStackTemplate item) {
        if (item.components().isEmpty()) return item;
        var split = item.components().split();
        var patch = DataComponentPatch.builder();
        split.removed().forEach(patch::remove);
        for (var entry : split.added()) {
            Object value = switch (entry.value()) {
                case Component c -> component(c);
                case ItemLore lore -> new ItemLore(changed(lore.lines(), this::component));
                case UseRemainder remainder -> new UseRemainder(item(remainder.convertInto()));
                case SignText sign -> new SignText(changed(sign.getMessages(false), this::component),
                        changed(sign.getMessages(true), this::component), sign.getColor(), sign.hasGlowingText());
                case ItemAttributeModifiers attrs -> new ItemAttributeModifiers(changed(attrs.modifiers(), e ->
                        e.display() instanceof ItemAttributeModifiers.Display.OverrideText label
                                ? new ItemAttributeModifiers.Entry(e.attribute(), e.modifier(), e.slot(),
                                        new ItemAttributeModifiers.Display.OverrideText(component(label.component()))) : e));
                case WrittenBookContent book -> book.withReplacedPages(
                        changed(book.pages(), page -> page.map(this::component)));
                case ContainerComponent<?> container -> container.copyWithContents(container.itemCopies().map(
                        stack -> stack.isEmpty() ? stack : item(ItemStackTemplate.fromNonEmptyStack(stack)).create()));
                default -> entry.value();
            };
            patch.set(TypedDataComponent.createUnchecked(entry.type(), value));
        }
        return new ItemStackTemplate(item.item(), item.count(), patch.build());
    }

    // Named dialogs save only a registry key. Inline dialogs save the labels and actions themselves.
    private Holder<Dialog> dialog(Holder<Dialog> holder) {
        if (holder.unwrapKey().isPresent()) return holder;
        var value = holder.value();
        var c = value.common();
        var common = new CommonDialogData(component(c.title()), mapped(c.externalTitle(), this::component),
                c.canCloseWithEscape(), c.pause(), c.afterAction(), changed(c.body(), body -> switch (body) {
                    case PlainMessage message -> message(message);
                    case ItemBody i -> new ItemBody(item(i.item()), mapped(i.description(), this::message),
                            i.showDecorations(), i.showTooltip(), i.width(), i.height());
                    default -> body;
                }), changed(c.inputs(), this::input));
        return Holder.direct(switch (value) {
            case NoticeDialog d -> new NoticeDialog(common, button(d.action()));
            case ConfirmationDialog d -> new ConfirmationDialog(common, button(d.yesButton()), button(d.noButton()));
            case MultiActionDialog d -> new MultiActionDialog(common, changed(d.actions(), this::button),
                    mapped(d.exitAction(), this::button), d.columns());
            case ServerLinksDialog d -> new ServerLinksDialog(common, mapped(d.exitAction(), this::button),
                    d.columns(), d.buttonWidth());
            case DialogListDialog d -> new DialogListDialog(common, d.dialogs().unwrapKey().isPresent()
                    ? d.dialogs() : HolderSet.direct(d.dialogs().stream().map(this::dialog).toList()),
                    mapped(d.exitAction(), this::button), d.columns(), d.buttonWidth());
            default -> value;
        });
    }

    private PlainMessage message(PlainMessage message) {
        return new PlainMessage(component(message.contents()), message.width());
    }

    private ActionButton button(ActionButton button) {
        var data = button.button();
        return new ActionButton(new CommonButtonData(component(data.label()), mapped(data.tooltip(), this::component),
                data.width()), mapped(button.action(), action -> switch (action) {
                    case CustomAll a -> new CustomAll(a.id(), mapped(a.additions(), CompoundTag::copy));
                    case StaticAction a -> new StaticAction(click(a.value()));
                    default -> action;
                }));
    }

    private Input input(Input input) {
        return new Input(input.key(), switch (input.control()) {
            case BooleanInput b -> new BooleanInput(component(b.label()), b.initial(), b.onTrue(), b.onFalse());
            case NumberRangeInput n -> new NumberRangeInput(n.width(), component(n.label()), n.labelFormat(), n.rangeInfo());
            case TextInput t -> new TextInput(t.width(), component(t.label()), t.labelVisible(), t.initial(),
                    t.maxLength(), t.multiline());
            case SingleOptionInput s -> new SingleOptionInput(s.width(), changed(s.entries(), e ->
                    new SingleOptionInput.Entry(e.id(), mapped(e.display(), this::component), e.initial())),
                    component(s.label()), s.labelVisible());
            default -> input.control();
        });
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
