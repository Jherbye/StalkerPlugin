package dev.stalker;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** Java-edition-only figure. Geyser/Bedrock clients usually can't see this. */
final class MannequinFigure implements FigureHandle {
    private final Mannequin m;

    private MannequinFigure(Mannequin m) { this.m = m; }

    static FigureHandle create(Plugin plugin, Player viewer, Location at) {
        Mannequin m = at.getWorld().spawn(at, Mannequin.class, e -> {
            e.setVisibleByDefault(false);   // nobody sees it unless we say so
            e.setPersistent(false);
            e.setInvulnerable(true);
            e.setSilent(true);
            e.setImmovable(true);
            e.setCustomNameVisible(false);
            e.setDescription(null);         // no "NPC" label under it
        });
        viewer.showEntity(plugin, m);       // ...except this one player
        return new MannequinFigure(m);
    }

    @Override public boolean isValid() { return m.isValid(); }
    @Override public World world() { return m.getWorld(); }
    @Override public Location eye() { return m.getEyeLocation(); }

    @Override public void faceTowards(Location target) {
        Location ml = m.getLocation();
        ml.setDirection(target.toVector().subtract(m.getEyeLocation().toVector()));
        m.setRotation(ml.getYaw(), ml.getPitch());
    }

    @Override public void moveTo(Location to) { m.teleport(to); }

    @Override public void wave() { m.swingMainHand(); }

    @Override public void remove() { m.remove(); }
}
