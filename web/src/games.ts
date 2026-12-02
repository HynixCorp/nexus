export const gameCatalog = [
  { id: "uhc", name: "Ultra Hardcore", pitch: "Gather supplies, survive without natural regeneration and fight through a shrinking border." },
  { id: "meetup", name: "UHC Meetup", pitch: "Start with combat gear and jump straight into the final fights of a UHC match." },
  { id: "hungergames", name: "Hunger Games", pitch: "Race for chest loot, pick your fights and outlast the field." },
  { id: "skywars", name: "SkyWars", pitch: "Loot a floating island, bridge across the void and eliminate the remaining teams." },
  { id: "fightclub", name: "FightClub", pitch: "Win pit duels and take your upgrades into the next round until one champion remains." },
  { id: "bedwars", name: "Bed Wars", pitch: "Defend your bed, collect resources and cut off your rivals’ respawns." },
  { id: "duels", name: "Duels", pitch: "Pick a kit and challenge a rival, or queue for a casual or ranked 1v1 or 2v2." },
  { id: "bridge", name: "The Bridge", pitch: "Build over the void and fight your way into the opposing team’s goal." },
  { id: "buildbattle", name: "Build Battle", pitch: "Build against the clock from a shared theme, then vote on the finished creations." },
  { id: "murdermystery", name: "Murder Mystery", pitch: "Stay alive as an innocent, hunt as the murderer or catch them as the detective." },
  { id: "tntgames", name: "TNT Games", pitch: "Outrun disappearing floors in TNT Run, pass the bomb in TNT Tag or clear the floor in Spleef." },
  { id: "arcade", name: "Arcade", pitch: "Play quick challenges from Block Party to Dragon Escape, or score points across a party rotation." },
] as const;

export function gameName(game: string) {
  return gameCatalog.find(({ id }) => id === game)?.name ?? (game === "survival" ? "Survival" : game || "Minecraft");
}
