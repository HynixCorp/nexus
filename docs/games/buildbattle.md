# Build Battle

Choose a theme, build in Creative, then tour the other plots and rate their builds. Every match generates its own enclosed plot grid and podium.

| Queue | Players per plot | How it plays |
| --- | ---: | --- |
| `solo` | 1 | Easy and normal themes, 4 minutes to build. |
| `teams` | Up to 2 | Share a plot and its tools. Use `/team invite` and `/team accept` before the match to stay together. At least three entrants are required by default. |
| `pro` | 1 | Hard themes and 2 minutes 30 seconds to build. |
| `guess-the-build` | 1 builder | Each entrant gets a turn building a secret theme. Everyone else guesses in chat. |

## Themes and ratings

Click one of the three theme options or enter `/buildbattle theme 1` through `/buildbattle theme 3`. You can change your vote until the ballot closes. Every option starts with one ticket and receives four more per vote by default. The server draws the winning ticket.

When building ends, everyone tours submitted plots in random order. Right-click a hotbar rating, or use `/buildbattle rate <1–6>`, to lock your choice. Rough, Promising, Solid, Polished, Remarkable and Showpiece are worth 1 through 6 points. Each entrant may rate each other plot once. Both members of a team are excluded from voting on their shared plot.

Plots rank by average rating, number of ratings, then their randomized tour order. A plot needs at least one rating to place. The top three visit the podium with the rest of the players before everyone visits the winning build for the highlight reel.

## Guess the Build

Each round starts with a category and masked theme. The builder sees the answer privately. The server reveals a new letter every 12 seconds by default and leaves at least one character hidden. Guesses are private and accept case, punctuation and accent variations as well as configured aliases.

A correct guess earns 12 points at the start of the round, falling linearly to 3 near the deadline. The builder earns 2 points for every correct guess. Each player can score once per round. The round ends when time runs out or every guesser has solved it. Places are decided by score, correct guesses and a random tiebreak. The winning player's own build is shown when they submitted one.

## Plot tools

Open `/buildbattle tools` while building to change the floor, set time or weather, cycle particles, pick heads or patterned banners, or reset your plot after confirmation. Changes apply to the plot and its visitors. Sneak to place blocks against doors, chests and other usable blocks. The Creative inventory includes modern building materials such as pale oak, copper grates and tuff. Fluids stay at their sources. Redstone components are capped and their signals are suppressed. TNT, spawning blocks, mobile decoration entities, fluid flow, fire spread and destructive world updates are disabled.

Hold an item or block and aim at a surface within the plot. Use `/buildbattle display item [upright|tilted|flat]` or `/buildbattle display block [upright|tilted|flat]` to place a pose. Aim at the supporting surface and use `/buildbattle display remove` to remove it. Each plot supports 12 displays by default.

## Private matches

Create **Custom Build Battle** from the Nexus lobby, choose **Private** visibility and select a mode. Add your players under **Members & whitelist**. The template requires Plus or higher. The owner or a player with `nexus.buildbattle.host` can run these commands in the waiting lobby.

| Command | Effect |
| --- | --- |
| `/buildbattle host themes Paper Lantern \| Snow Fox \| Garden` | Replace the theme deck with 3–24 distinct pipe-separated names for this match. Bare `themes` restores the packaged deck. |
| `/buildbattle host start` | Start the countdown when the arena and minimum roster are ready. |
| `/buildbattle host cancel` | Cancel a pending start or countdown. |

## Server configuration

Paper saves `config.yml` and `themes.yml` in `plugins/NexusBuildBattle`. Restart the server to apply edits. Server settings override `config.yml`. The chart supplies four public fleets and the player-creatable template. The dev overlay disables the four fleets.

| Setting | Default |
| --- | --- |
| `game.mode`, `game.max-players` | `solo`, 16 |
| `game.min-players` | 3 for teams, 2 for the other modes |
| `game.countdown-seconds`, `game.recycle-seconds` | 8, 12 |
| `buildbattle.ballot-seconds`, `buildbattle.review-seconds`, `buildbattle.podium-seconds` | 12, 12 per plot, 5 |
| `buildbattle.build-seconds`, `buildbattle.pro-build-seconds` | 240, 150 |
| `buildbattle.recent-themes`, `buildbattle.theme-vote-weight` | 6, 4 |
| `buildbattle.guess.*` | Round time, hint interval, points and maximum rounds |
| `buildbattle.plot.*` | Plot dimensions, redstone/fluid/display caps and block writes per tick |

Each theme defines a name, category, difficulty, weight and optional aliases. Recent selections are excluded while enough alternatives remain.

## Theme history persistence

Build Battle shares the built-in deck's bounded history using `buildbattle.recent-themes`. Official servers share by fleet, or by template when no fleet is set. Custom servers share by owner and template. Servers merge a newly played theme into the latest history after a version conflict. Standalone servers use the existing local `recent-themes.txt` file. A host-supplied theme deck has its own in-memory history for that match.

## Match stats

| Stat | Award |
| --- | --- |
| `games_played` | One per entrant when the match begins. |
| `wins` | One per winning player, including both members of a winning team. |
| `top3_finishes` | One to each player whose result has a podium place. |
| `votes_received_points` | Sum of the final locked ratings on the player's plot, credited to each team member. |
| `guesses_correct` | One per solved Guess the Build round. |
| `builds_completed` | One for each submitted plot, credited to each owner. Changing the atmosphere or floor also counts as a submission. |

The shared game API can report a `deaths` delta for disconnect expiry when operators shorten the default one-hour reconnect grace.

## Verification

Run `./gradlew :games:buildbattle:build --console=plain` for the module tests. Run `python3 tools/bots/local.py buildbattle` with Java 25 on a dedicated test machine for the two-client scenario. Both clients place real blocks and rate the other plot with hotbar items. The scenario checks the 6–1 podium, highlight, winner and standalone result shutdown. [Headless multiplayer fixture](../testing-e2e.md)
