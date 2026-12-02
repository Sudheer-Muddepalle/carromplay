package com.example.carrom;

import java.util.ArrayList;
import java.util.List;

/**
 * A complete carrom engine for ONE game: board layout, a deterministic physics
 * simulation of a single shot, and the rules that decide what the shot means
 * (own / opponent coins, the queen and its cover, striker fouls, winning).
 *
 * It has no Spring or JSON dependency, so it can be tested on its own.
 *
 * Coordinates: the board is a square of {@link #BOARD} units with the origin at the
 * top-left. White always sits at the BOTTOM and Black at the TOP in these "canonical"
 * coordinates; the browser rotates the picture 180 degrees for Black.
 *
 * Bodies: id 0 = queen, ids 1..9 = white coins, ids 10..18 = black coins,
 * id 19 = the striker (only exists while a shot is running).
 */
public class CarromGame {

    // ---------------------------------------------------------------- geometry
    public static final double BOARD = 740;
    public static final double CENTER = BOARD / 2;
    public static final double COIN_R = 16;
    public static final double STRIKER_R = 21;
    public static final double POCKET_R = 28;          // a body is pocketed when its centre is this close to a pocket centre
    public static final double POCKET_INSET = 12;      // pocket centres sit this far in from each corner
    public static final double BASE_OFFSET = 112;      // baseline distance from the player's edge
    public static final double BASE_MIN_X = 150;
    public static final double BASE_MAX_X = BOARD - 150;

    // ----------------------------------------------------------------- bodies
    public static final int QUEEN = 0;
    public static final int FIRST_WHITE = 1;
    public static final int FIRST_BLACK = 10;
    public static final int STRIKER = 19;
    public static final int COINS = 19;
    public static final int BODIES = 20;

    // ----------------------------------------------------------------- physics
    private static final double DT = 1.0 / 240.0;
    private static final int FRAME_STEPS = 8;                      // one keyframe every 8 steps = 30 fps
    public static final int FPS = (int) Math.round(1.0 / DT / FRAME_STEPS);
    private static final int MAX_STEPS = 240 * 14;                 // a shot never runs longer than 14 s
    private static final double MIN_SPEED = 260, MAX_SPEED = 2700; // units / second
    private static final double DRAG = 1.15;                       // exponential slow-down per second
    private static final double SLIDE = 55;                        // constant deceleration (units / s^2)
    private static final double STOP_SPEED = 7;
    private static final double WALL_E = 0.78;                     // bounciness of the cushions
    private static final double COIN_E = 0.90;                     // bounciness coin <-> coin / striker
    private static final double COIN_MASS = 1.0, STRIKER_MASS = 2.7;
    private static final double HIDDEN = -100;

    private static final double[][] POCKETS = {
            {POCKET_INSET, POCKET_INSET},
            {BOARD - POCKET_INSET, POCKET_INSET},
            {POCKET_INSET, BOARD - POCKET_INSET},
            {BOARD - POCKET_INSET, BOARD - POCKET_INSET}};

    // queen states
    public static final int Q_BOARD = 0, Q_PENDING = 1, Q_WHITE = 2, Q_BLACK = 3;

    /** The keyframes of one shot plus a neutral, human-readable summary of what happened. */
    public static final class Shot {
        public final boolean byWhite;
        /** Each frame is 2*BODIES numbers: x0,y0,x1,y1,... (HIDDEN when a body is not on the board). */
        public final List<double[]> frames = new ArrayList<>();
        public final List<String> summary = new ArrayList<>();
        Shot(boolean byWhite) { this.byWhite = byWhite; }
    }

    // ------------------------------------------------------------------ state
    private final double[] cx = new double[COINS], cy = new double[COINS];
    private final boolean[] onBoard = new boolean[COINS];
    private boolean whiteToMove = true;
    private int queenState = Q_BOARD;
    private boolean queenPendingWhite;

    private String result = null;         // "w" or "b" once finished
    private String reason = null;
    private int points = 0;               // points the winner earned

    public CarromGame() {
        layout();
    }

    // ---------------------------------------------------------------- layout
    private void layout() {
        double r = COIN_R * 1.02;
        double start = -Math.PI / 2;      // first coin points "up" the board
        place(QUEEN, CENTER, CENTER);

        int w = FIRST_WHITE, b = FIRST_BLACK;
        // inner ring: 6 coins touching the queen, alternating colours
        for (int i = 0; i < 6; i++) {
            double a = start + i * Math.PI / 3;
            int id = (i % 2 == 0) ? w++ : b++;
            place(id, CENTER + Math.cos(a) * 2 * r, CENTER + Math.sin(a) * 2 * r);
        }
        // outer ring: 12 coins, alternating colours around the ring
        for (int i = 0; i < 12; i++) {
            double a = start + i * Math.PI / 6;
            double d = (i % 2 == 0) ? 4 * r : 2 * Math.sqrt(3) * r;   // 6 in line with the inner coins, 6 in the gaps
            int id = (i % 2 == 0) ? w++ : b++;
            place(id, CENTER + Math.cos(a) * d, CENTER + Math.sin(a) * d);
        }
    }

    private void place(int id, double x, double y) {
        cx[id] = x; cy[id] = y; onBoard[id] = true;
    }

    // --------------------------------------------------------------- getters
    public boolean isWhiteToMove() { return whiteToMove; }
    public String getResult() { return result; }
    public String getReason() { return reason; }
    public int getPoints() { return points; }
    public int getQueenState() { return queenState; }
    public boolean isQueenPendingWhite() { return queenPendingWhite; }
    public boolean isOnBoard(int id) { return onBoard[id]; }
    public double coinX(int id) { return cx[id]; }
    public double coinY(int id) { return cy[id]; }

    public static boolean isWhiteCoin(int id) { return id >= FIRST_WHITE && id < FIRST_BLACK; }
    public static double baselineY(boolean white) { return white ? BOARD - BASE_OFFSET : BASE_OFFSET; }

    /** How many coins of a colour are still on the board. */
    public int coinsLeft(boolean white) {
        int n = 0;
        int from = white ? FIRST_WHITE : FIRST_BLACK;
        for (int id = from; id < from + 9; id++) if (onBoard[id]) n++;
        return n;
    }

    public void resign(boolean whiteResigns) {
        if (result != null) return;
        result = whiteResigns ? "b" : "w";
        reason = "opponent resigned";
        points = 0;
    }

    // ------------------------------------------------------------------ shot
    /**
     * Plays one shot for the side to move.
     *
     * @param px    striker position along the baseline (clamped into the legal range)
     * @param dx,dy direction of the shot in canonical coordinates (any length)
     * @param power 0..1
     * @return the finished shot (frames + summary), or an error message if the shot is not allowed
     */
    public ShotResult shoot(double px, double dx, double dy, double power) {
        if (result != null) return ShotResult.error("The game is over");
        double len = Math.hypot(dx, dy);
        if (Double.isNaN(px) || Double.isNaN(len) || Double.isNaN(power) || len < 1e-6)
            return ShotResult.error("Bad shot");

        px = Math.max(BASE_MIN_X, Math.min(BASE_MAX_X, px));
        double py = baselineY(whiteToMove);
        for (int id = 0; id < COINS; id++) {
            if (onBoard[id] && Math.hypot(cx[id] - px, cy[id] - py) < STRIKER_R + COIN_R + 0.5)
                return ShotResult.error("The striker is blocked by a coin - slide it along the line");
        }
        power = Math.max(0.05, Math.min(1.0, power));
        double speed = MIN_SPEED + (MAX_SPEED - MIN_SPEED) * power;

        Shot shot = new Shot(whiteToMove);
        List<Integer> pocketed = new ArrayList<>();
        boolean strikerIn = simulate(shot, px, py, dx / len * speed, dy / len * speed, pocketed);
        resolve(shot, pocketed, strikerIn);
        return ShotResult.ok(shot);
    }

    /** Either a finished shot or an error message. */
    public static final class ShotResult {
        public final Shot shot;
        public final String error;
        private ShotResult(Shot s, String e) { shot = s; error = e; }
        static ShotResult ok(Shot s) { return new ShotResult(s, null); }
        static ShotResult error(String e) { return new ShotResult(null, e); }
    }

    // ------------------------------------------------------------ simulation
    /** Runs the physics. Fills shot.frames, updates coin positions, lists pocketed coins. Returns true if the striker was pocketed. */
    private boolean simulate(Shot shot, double sx, double sy, double svx, double svy, List<Integer> pocketed) {
        double[] x = new double[BODIES], y = new double[BODIES], vx = new double[BODIES], vy = new double[BODIES];
        double[] rad = new double[BODIES], inv = new double[BODIES];
        boolean[] alive = new boolean[BODIES];
        double[] pocketX = new double[BODIES], pocketY = new double[BODIES];
        boolean[] showAtPocket = new boolean[BODIES];

        for (int i = 0; i < COINS; i++) {
            x[i] = cx[i]; y[i] = cy[i]; alive[i] = onBoard[i];
            rad[i] = COIN_R; inv[i] = 1.0 / COIN_MASS;
        }
        x[STRIKER] = sx; y[STRIKER] = sy; vx[STRIKER] = svx; vy[STRIKER] = svy;
        alive[STRIKER] = true; rad[STRIKER] = STRIKER_R; inv[STRIKER] = 1.0 / STRIKER_MASS;

        boolean strikerIn = false;
        shot.frames.add(frame(x, y, alive, showAtPocket, pocketX, pocketY));

        for (int step = 1; step <= MAX_STEPS; step++) {
            double drag = Math.exp(-DRAG * DT);
            boolean moving = false;

            for (int i = 0; i < BODIES; i++) {
                if (!alive[i]) continue;
                x[i] += vx[i] * DT;
                y[i] += vy[i] * DT;
                double sp = Math.hypot(vx[i], vy[i]);
                if (sp > 0) {
                    double ns = sp * drag - SLIDE * DT;
                    if (ns < STOP_SPEED) { vx[i] = 0; vy[i] = 0; }
                    else { vx[i] *= ns / sp; vy[i] *= ns / sp; moving = true; }
                }
            }

            // pockets first, so a body sliding along a cushion can still drop in
            for (int i = 0; i < BODIES; i++) {
                if (!alive[i]) continue;
                for (double[] p : POCKETS) {
                    if (Math.hypot(x[i] - p[0], y[i] - p[1]) < POCKET_R) {
                        alive[i] = false;
                        showAtPocket[i] = true; pocketX[i] = p[0]; pocketY[i] = p[1];
                        vx[i] = vy[i] = 0;
                        if (i == STRIKER) strikerIn = true; else pocketed.add(i);
                        break;
                    }
                }
            }

            // cushions
            for (int i = 0; i < BODIES; i++) {
                if (!alive[i]) continue;
                double r = rad[i];
                if (x[i] < r)          { x[i] = r;          vx[i] = Math.abs(vx[i]) * WALL_E; }
                if (x[i] > BOARD - r)  { x[i] = BOARD - r;  vx[i] = -Math.abs(vx[i]) * WALL_E; }
                if (y[i] < r)          { y[i] = r;          vy[i] = Math.abs(vy[i]) * WALL_E; }
                if (y[i] > BOARD - r)  { y[i] = BOARD - r;  vy[i] = -Math.abs(vy[i]) * WALL_E; }
            }

            // body <-> body (two passes keep packed clusters stable)
            for (int pass = 0; pass < 2; pass++) {
                for (int a = 0; a < BODIES; a++) {
                    if (!alive[a]) continue;
                    for (int b = a + 1; b < BODIES; b++) {
                        if (!alive[b]) continue;
                        double ddx = x[b] - x[a], ddy = y[b] - y[a];
                        double min = rad[a] + rad[b];
                        double d2 = ddx * ddx + ddy * ddy;
                        if (d2 >= min * min) continue;
                        double d = Math.sqrt(d2);
                        double nx, ny;
                        if (d < 1e-9) { nx = 1; ny = 0; d = 0; } else { nx = ddx / d; ny = ddy / d; }
                        double tot = inv[a] + inv[b];
                        double overlap = min - d;
                        x[a] -= nx * overlap * inv[a] / tot; y[a] -= ny * overlap * inv[a] / tot;
                        x[b] += nx * overlap * inv[b] / tot; y[b] += ny * overlap * inv[b] / tot;
                        double rel = (vx[b] - vx[a]) * nx + (vy[b] - vy[a]) * ny;
                        if (rel < 0) {
                            double j = -(1 + COIN_E) * rel / tot;
                            vx[a] -= j * inv[a] * nx; vy[a] -= j * inv[a] * ny;
                            vx[b] += j * inv[b] * nx; vy[b] += j * inv[b] * ny;
                            moving = true;
                        }
                    }
                }
            }

            boolean last = !moving || step == MAX_STEPS;
            if (step % FRAME_STEPS == 0 || last) {
                shot.frames.add(frame(x, y, alive, showAtPocket, pocketX, pocketY));
                java.util.Arrays.fill(showAtPocket, false);
            }
            if (last) break;
        }

        // write the settled coins back
        for (int i = 0; i < COINS; i++) {
            onBoard[i] = alive[i];
            if (alive[i]) { cx[i] = x[i]; cy[i] = y[i]; }
        }
        return strikerIn;
    }

    private static double[] frame(double[] x, double[] y, boolean[] alive, boolean[] showAtPocket,
                                  double[] pocketX, double[] pocketY) {
        double[] f = new double[BODIES * 2];
        for (int i = 0; i < BODIES; i++) {
            if (alive[i])             { f[2 * i] = x[i];       f[2 * i + 1] = y[i]; }
            else if (showAtPocket[i]) { f[2 * i] = pocketX[i]; f[2 * i + 1] = pocketY[i]; }
            else                      { f[2 * i] = HIDDEN;     f[2 * i + 1] = HIDDEN; }
        }
        return f;
    }

    // ----------------------------------------------------------------- rules
    private void resolve(Shot shot, List<Integer> pocketed, boolean strikerIn) {
        boolean me = whiteToMove;                        // the shooter
        List<Integer> own = new ArrayList<>();
        int oppCount = 0;
        boolean queenNow = false;
        for (int id : pocketed) {
            if (id == QUEEN) queenNow = true;
            else if (isWhiteCoin(id) == me) own.add(id);
            else oppCount++;
        }
        boolean pendingBefore = queenState == Q_PENDING;
        boolean continues;

        if (strikerIn) {
            shot.summary.add("Foul - the striker was pocketed");
            for (int id : own) putBackInCentre(id);
            if (queenNow || pendingBefore) { putBackInCentre(QUEEN); queenState = Q_BOARD; }
            int penalty = firstOffBoard(me);
            if (penalty >= 0) { putBackInCentre(penalty); shot.summary.add("A coin goes back to the centre as a penalty"); }
            else if (!own.isEmpty()) shot.summary.add("The coin goes back to the centre");
            if (oppCount > 0) shot.summary.add(oppCount == 1 ? "The opponent's coin stays pocketed" : "The opponent's coins stay pocketed");
            continues = false;
        } else {
            if (pendingBefore) {
                if (!own.isEmpty()) {
                    queenState = me ? Q_WHITE : Q_BLACK;
                    shot.summary.add("Queen covered!");
                } else {
                    putBackInCentre(QUEEN);
                    queenState = Q_BOARD;
                    shot.summary.add("Queen not covered - back to the centre");
                }
            }
            if (queenNow) {
                if (!own.isEmpty()) {
                    queenState = me ? Q_WHITE : Q_BLACK;
                    shot.summary.add("Queen pocketed and covered!");
                } else {
                    queenState = Q_PENDING;
                    queenPendingWhite = me;
                    shot.summary.add("Queen pocketed - pocket one of your coins to cover it");
                }
            }
            if (!own.isEmpty()) shot.summary.add(own.size() == 1 ? "Pocketed 1 coin" : "Pocketed " + own.size() + " coins");
            if (oppCount > 0) shot.summary.add(oppCount == 1 ? "Pocketed an opponent's coin (it counts for them)"
                    : "Pocketed " + oppCount + " opponent coins (they count for them)");
            if (pocketed.isEmpty() && !pendingBefore) shot.summary.add("No coin pocketed");
            continues = !own.isEmpty() || queenState == Q_PENDING;
        }

        // A colour can only be finished once the queen has been won; otherwise its last coin comes back.
        for (boolean white : new boolean[]{me, !me}) {
            if (coinsLeft(white) == 0 && (queenState == Q_BOARD || queenState == Q_PENDING)) {
                int back = lastPocketedOfColour(pocketed, white);
                if (back < 0) back = firstOffBoardHighest(white);
                putBackInCentre(back);
                shot.summary.add("The queen must be won first - a coin goes back to the centre");
            }
        }

        boolean whiteDone = coinsLeft(true) == 0, blackDone = coinsLeft(false) == 0;
        if ((whiteDone || blackDone) && queenState != Q_BOARD && queenState != Q_PENDING) {
            boolean winnerWhite = (whiteDone && blackDone) ? me : whiteDone;
            result = winnerWhite ? "w" : "b";
            int queenBonus = (queenState == (winnerWhite ? Q_WHITE : Q_BLACK)) ? 3 : 0;
            points = coinsLeft(!winnerWhite) + queenBonus;
            reason = "all coins pocketed";
            return;
        }

        whiteToMove = continues ? me : !me;
        if (continues) shot.summary.add("Plays again");
    }

    private int firstOffBoard(boolean white) {
        int from = white ? FIRST_WHITE : FIRST_BLACK;
        for (int id = from; id < from + 9; id++) if (!onBoard[id]) return id;
        return -1;
    }

    private int firstOffBoardHighest(boolean white) {
        int from = white ? FIRST_WHITE : FIRST_BLACK;
        for (int id = from + 8; id >= from; id--) if (!onBoard[id]) return id;
        return -1;
    }

    private int lastPocketedOfColour(List<Integer> pocketed, boolean white) {
        for (int i = pocketed.size() - 1; i >= 0; i--) {
            int id = pocketed.get(i);
            if (id != QUEEN && isWhiteCoin(id) == white && !onBoard[id]) return id;
        }
        return -1;
    }

    /** Puts a coin on the centre spot, or on the nearest free spot around it. */
    private void putBackInCentre(int id) {
        if (id < 0) return;
        onBoard[id] = false;
        double step = 2 * COIN_R + 1;
        for (int ring = 0; ring < 12; ring++) {
            int n = ring == 0 ? 1 : 6 * ring;
            for (int k = 0; k < n; k++) {
                double a = 2 * Math.PI * k / n;
                double px = CENTER + Math.cos(a) * ring * step, py = CENTER + Math.sin(a) * ring * step;
                if (isFree(px, py)) { place(id, px, py); return; }
            }
        }
        place(id, CENTER, CENTER);   // cannot happen with 19 coins; keeps the method total
    }

    private boolean isFree(double px, double py) {
        for (int i = 0; i < COINS; i++)
            if (onBoard[i] && Math.hypot(cx[i] - px, cy[i] - py) < 2 * COIN_R + 0.5) return false;
        return true;
    }
}
