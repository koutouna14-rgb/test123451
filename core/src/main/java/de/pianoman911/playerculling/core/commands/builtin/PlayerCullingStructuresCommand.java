package de.pianoman911.playerculling.core.commands.builtin;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import de.pianoman911.playerculling.core.culling.CullShip;
import de.pianoman911.playerculling.core.freecam.StructureExposure;
import de.pianoman911.playerculling.platformcommon.platform.command.PlatformCommandSender;
import de.pianoman911.playerculling.platformcommon.platform.command.PlatformCommandSourceStack;
import de.pianoman911.playerculling.platformcommon.platform.entity.PlatformEntity;
import de.pianoman911.playerculling.platformcommon.platform.world.PlatformStructure;
import de.pianoman911.playerculling.platformcommon.platform.world.PlatformWorld;
import net.kyori.adventure.text.format.NamedTextColor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static de.pianoman911.playerculling.core.commands.PlayerCullingCommand.literal;
import static net.kyori.adventure.text.Component.text;

/**
 * {@code /playerculling structures}: lists the generated structures around the executor (loaded chunks, radius
 * {@value #RADIUS}) with their real bounding box Y range, and compares it with {@code culling.freecam.ceiling-y}.
 * It reports facts from the server's own worldgen data instead of estimates. Dungeons, fossils and geodes are
 * features, not structures, so they do not show up here.
 */
public final class PlayerCullingStructuresCommand {

    private static final int RADIUS = 3;
    private static final int MAX_LINES = 30;

    private PlayerCullingStructuresCommand() {
    }

    public static LiteralArgumentBuilder<PlatformCommandSourceStack> getNode(CullShip ship) {
        return literal("structures")
                .requires(ctx -> ctx.getExecutor() != null && ctx.getSender().hasPermission("playerculling.command.structures"))
                .executes(ctx -> execute(ctx.getSource().getSender(), Objects.requireNonNull(ctx.getSource().getExecutor()), ship));
    }

    private static int execute(PlatformCommandSender sender, PlatformEntity executor, CullShip ship) {
        int ceiling = ship.getConfig().getDelegate().culling.freecam.ceilingY;
        PlatformWorld world = executor.getWorld();
        int cx = executor.getPosition().getFloorX() >> 4, cz = executor.getPosition().getFloorZ() >> 4;

        Set<PlatformStructure> found = new LinkedHashSet<>(); // the same structure is reported by every chunk it touches
        for (int dx = -RADIUS; dx <= RADIUS; dx++) {
            for (int dz = -RADIUS; dz <= RADIUS; dz++) {
                found.addAll(world.getStructures(cx + dx, cz + dz));
            }
        }
        sender.sendMessage(text("ceiling-y is " + ceiling + ", loaded chunks within " + RADIUS + " of you, "
                + found.size() + " structure(s):", NamedTextColor.GREEN));
        if (found.isEmpty()) {
            sender.sendMessage(text("None found (or this platform has no structure data).", NamedTextColor.GRAY));
            return Command.SINGLE_SUCCESS;
        }
        List<PlatformStructure> sorted = new ArrayList<>(found);
        sorted.sort(Comparator.comparing(PlatformStructure::id).thenComparingInt(PlatformStructure::minY));
        int shown = 0;
        for (PlatformStructure s : sorted) {
            if (shown++ >= MAX_LINES) {
                sender.sendMessage(text("... " + (sorted.size() - MAX_LINES) + " more", NamedTextColor.GRAY));
                break;
            }
            StructureExposure.Kind kind = StructureExposure.classify(s.minY(), s.maxY(), ceiling);
            NamedTextColor color = switch (kind) {
                case INSIDE -> NamedTextColor.GREEN;
                case STRADDLES -> NamedTextColor.YELLOW;
                case ABOVE -> NamedTextColor.RED;
            };
            String note = switch (kind) {
                case INSIDE -> "inside the hidden range";
                case STRADDLES -> "part above ceiling-y stays real";
                case ABOVE -> "above ceiling-y, not covered";
            };
            sender.sendMessage(text(s.id() + "  Y " + s.minY() + ".." + s.maxY() + "  at " + s.minX() + "," + s.minZ()
                    + "  " + note, color));
        }
        return Command.SINGLE_SUCCESS;
    }
}
