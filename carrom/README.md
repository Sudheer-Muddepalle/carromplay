# Online Carrom (Spring Boot + WebSocket)

Two players, two phones, same room code. Same structure as the chess project.

## Run locally
    mvn spring-boot:run
Open http://<your-computer-ip>:8080 on both phones (same Wi-Fi), enter the same room code.
First player in is White (bottom of the board, breaks first); after each finished game the colours swap.

## Deploy (Render)
Push this folder to GitHub, create a Render Web Service, language = Docker. No other settings needed.
Render sets PORT automatically; the app reads it.

## How it plays
1. Slide the striker along your baseline with the slider.
2. Touch the board and drag **back** (like a slingshot); the further you pull, the harder the shot.
   A dotted guide shows where the striker first touches a coin or cushion.
3. Release to shoot. Both phones watch the same animation.

The board is rotated for Black, so each player always sees their own side at the bottom.

## Rules implemented
- 9 white coins, 9 black coins and the queen, in the standard centre layout. Pocket all of yours to win.
- Pocket one of your own coins and you shoot again; otherwise the turn passes.
- Pocketing an opponent's coin stays pocketed and counts for them (so it helps them).
- **Queen:** pocket it, then pocket one of your own coins to cover it (same shot, or the very next one).
  If you fail to cover it, it returns to the centre. Nobody can finish before the queen is won:
  if a colour's last coin drops while the queen is still in play, that coin goes back to the centre.
- **Foul:** if the striker is pocketed, the own coins (and queen) pocketed in that shot return to the centre,
  one earlier pocketed coin of yours returns as a penalty, and the turn passes.
- **Scoring:** the winner gets 1 point per coin the opponent still has on the board, plus 3 if they won the queen.
  Running totals are kept per player for the room. Resigning ends the game (no points).
- The striker cannot be placed touching a coin. The server validates every shot.

## How it is built
| File | Role |
|---|---|
| `CarromGame.java` | Board layout, physics for one shot (fixed 1/240 s steps, circle collisions, cushions, pockets) and all the rules. No Spring dependency. |
| `CarromRoom.java` | Two seats tied to a browser token, turn order, JSON messages. No Spring dependency. |
| `CarromWebSocketHandler.java` / `WebSocketConfig.java` | Thin Spring adapter, endpoint `/ws/carrom`. |
| `static/index.html` | Canvas board, aiming, animation. |

The **server is authoritative**: a client only sends `{x, dx, dy, power}`; the server simulates the shot,
decides the outcome and sends every keyframe (30 fps) plus the final positions to both players,
so the two phones can never disagree.

Tunable physics constants (friction, bounciness, max speed, pocket size) are at the top of `CarromGame.java`.
