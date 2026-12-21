package dev.stalker;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

/** Something the haunted player sees in the distance (Citizens NPC or Mannequin). */
interface FigureHandle {
    boolean isValid();
    World world();
    Location eye();
    void faceTowards(Location target);
    void moveTo(Location to);
    void remove();
    default void wave() { }
    default void allow(Player p) { }
}
