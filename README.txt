Stalker – silent night-time horror plugin (Paper 26.1+, Java 25)

BUILD:  mvn package   ->  target/Stalker.jar
        (or push this folder to GitHub; the Actions workflow builds the jar for you)
INSTALL: drop Stalker.jar in plugins/, start server, edit plugins/Stalker/config.yml
ADMIN:  /stalker reload      /stalker test <footsteps|ambient|figure|torches>
FIGURE: install Citizens (optional) so Bedrock/Geyser players can see the figure (config: events.figure.mode).
LEARNING: the Stalker learns who plays near whom (memory.yml) and can "mimic" a friend who is
          offline/far away: their skin, armor and a few seconds of real movement. Needs Citizens.
          /stalker memory  (your top learned players)   /stalker test mimic
          Players with stalker.immune are never learned or copied (opt-out).
          Add "mimic: 6" under weights: in an existing config.yml to enable natural mimic events.
VEYLORA: optional permanent lore. /stalker start veylora (cannot be undone in-game). /stalker veylora shows status.
         Edit her story in plugins/Stalker/veylora-lore.yml. Discord + AI settings are under 'veylora:' in config.yml.
UPDATES: the console and online ops are told when a newer version is on Modrinth.
