package mage.player.ai;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import mage.MageObject;
import mage.abilities.Ability;
import mage.abilities.ActivatedAbility;
import mage.abilities.PlayLandAbility;
import mage.abilities.SpellAbility;
import mage.abilities.effects.common.AttachEffect;
import mage.cards.Card;
import mage.constants.AbilityType;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.counters.Counter;
import mage.counters.Counters;
import mage.game.Game;
import mage.game.combat.CombatGroup;
import mage.game.events.GameEvent;
import mage.game.permanent.Permanent;
import mage.game.permanent.PermanentToken;
import mage.game.stack.Spell;
import mage.game.stack.StackAbility;
import mage.game.stack.StackObject;
import mage.players.Player;
import mage.target.Target;
import org.apache.log4j.Logger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * MagicLP's network in an XMage seat: priority plays (with their targets and modes), attacks,
 * blocks and mulligans come from a MagicLP decision server; everything else (mana payment,
 * choices, triggered-ability targets, X, cards to bottom) is the mad AI's.
 * <p>
 * The decision server (ml/xmage_spike/decide_server.py in MagicLP) listens on
 * $MAGICLP_DECIDE (host:port, default 127.0.0.1:17300) and answers one JSON line per
 * question: {"game", "me", "question", "rows", "state", ...} -> {"pick": k}. If it can't be
 * reached, the seat falls back to the mad AI for that decision.
 */
public class MagicLPPlayer extends ComputerPlayer7 {

    private static final Logger logger = Logger.getLogger(MagicLPPlayer.class);
    private static final Gson GSON = new Gson();

    // Question ids, as in MagicLP's encoder.
    private static final int Q_MULLIGAN = 2, Q_PRIORITY = 4, Q_ATTACK = 5, Q_BLOCK = 7;
    private static final int CAST_CAP = 2;      // casts of one card per turn
    private static final int ACT_CAP = 3;       // activations of one ability per turn
    private static final int STEP_ACT_CAP = 20; // plays in one step before passing regardless
    private static final int OPTIONS_CAP = 32;  // target/mode variants offered per ability

    private static final ThreadLocal<Conn> CONN = new ThreadLocal<>();

    private int capTurn = -1;
    private Map<String, Integer> actCount = new HashMap<>();
    private String stepKey = "";
    private int stepActs = 0;
    private String blockKey = "";
    private int blockTries = 0;

    public MagicLPPlayer(String name, RangeOfInfluence range, int skill) {
        super(name, range, skill);
    }

    public MagicLPPlayer(final MagicLPPlayer player) {
        super(player);
        this.capTurn = player.capTurn;
        this.actCount = new HashMap<>(player.actCount);
        this.stepKey = player.stepKey;
        this.stepActs = player.stepActs;
        this.blockKey = player.blockKey;
        this.blockTries = player.blockTries;
    }

    @Override
    public MagicLPPlayer copy() {
        return new MagicLPPlayer(this);
    }

    // --- priority ----------------------------------------------------------

    @Override
    public boolean priority(Game game) {
        if (game.isSimulation()) {
            return super.priority(game);
        }
        game.resumeTimer(getTurnControlledBy());
        try {
            return netPriority(game);
        } finally {
            game.pauseTimer(getTurnControlledBy());
        }
    }

    private boolean netPriority(Game game) {
        game.getState().setPriorityPlayerId(playerId);
        game.firePriorityEvent(playerId);
        int turn = game.getTurnNum();
        if (turn != capTurn) {
            capTurn = turn;
            actCount.clear();
        }
        String sk = turn + "|" + game.getTurnStepType();
        if (!sk.equals(stepKey)) {
            stepKey = sk;
            stepActs = 0;
        }
        if (stepActs >= STEP_ACT_CAP) {
            pass(game);
            return false;
        }

        List<Object> rows = new ArrayList<>();
        List<Ability> back = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        rows.add(Collections.singletonList("pass"));
        back.add(null);
        keys.add(null);
        Map<UUID, Integer> perSource = new HashMap<>();
        for (ActivatedAbility ability : getPlayable(game, true)) {
            if (ability.isManaAbility()) {
                continue;
            }
            String kind = ability instanceof PlayLandAbility ? "land"
                    : ability instanceof SpellAbility ? "cast" : "activate";
            int k = 0;
            if (kind.equals("activate")) {
                k = perSource.merge(ability.getSourceId(), 1, Integer::sum) - 1;
            }
            String key = ability.getSourceId() + "|" + kind + "|" + k;
            if (actCount.getOrDefault(key, 0) >= (kind.equals("activate") ? ACT_CAP : CAST_CAP)) {
                continue;
            }
            List<Ability> options = getPlayableOptions(ability, game);
            if (options.isEmpty()) {
                options = Collections.singletonList(ability);
            } else if (options.size() > OPTIONS_CAP) {
                options = options.subList(0, OPTIONS_CAP);
            }
            String src = ability.getSourceId().toString();
            for (Ability option : options) {
                if (noopAttach(option, game)) {
                    continue;
                }
                List<Object> row = new ArrayList<>();
                row.add(kind);
                row.add(src);
                if (kind.equals("activate")) {
                    row.add(k);
                }
                if (!kind.equals("land")) {
                    row.add(targetsOf(option, game));
                }
                rows.add(row);
                back.add(option);
                keys.add(key);
            }
        }
        if (rows.size() == 1) {
            pass(game);
            return false;
        }
        int pick = ask(game, Q_PRIORITY, rows, null, null);
        if (pick < 0) {
            return super.priority(game);
        }
        Ability chosen = back.get(pick);
        if (chosen == null) {
            pass(game);
            return false;
        }
        actCount.merge(keys.get(pick), 1, Integer::sum);
        stepActs++;
        for (Target target : chosen.getTargets()) {
            for (UUID id : target.getTargets()) {
                target.updateTarget(id, game);
                if (!target.isNotTarget()) {
                    game.addSimultaneousEvent(GameEvent.getEvent(GameEvent.EventType.TARGETED, id, chosen, chosen.getControllerId()));
                }
            }
        }
        activateAbility((ActivatedAbility) chosen, game);
        // Keep priority: the game asks again, with the spell on the stack, until we pass.
        return true;
    }

    /** Equip (or any attach ability) onto the permanent its source is already attached to does nothing. */
    private static boolean noopAttach(Ability ability, Game game) {
        if (ability.getEffects().stream().noneMatch(e -> e instanceof AttachEffect)) {
            return false;
        }
        Permanent source = game.getPermanent(ability.getSourceId());
        if (source == null || source.getAttachedTo() == null) {
            return false;
        }
        for (Target target : ability.getTargets()) {
            if (target.getTargets().contains(source.getAttachedTo())) {
                return true;
            }
        }
        return false;
    }

    private List<Object> targetsOf(Ability ability, Game game) {
        List<Object> out = new ArrayList<>();
        for (Target target : ability.getTargets()) {
            for (UUID id : target.getTargets()) {
                Player p = game.getPlayer(id);
                if (p != null) {
                    out.add(Collections.singletonList(p.getId().equals(playerId) ? "me" : "opp"));
                } else {
                    out.add(Arrays.asList("obj", id.toString()));
                }
            }
        }
        return out;
    }

    // --- combat --------------------------------------------------------------

    @Override
    public void selectAttackers(Game game, UUID attackingPlayerId) {
        if (game.isSimulation()) {
            super.selectAttackers(game, attackingPlayerId);
            return;
        }
        UUID defender = game.getOpponents(playerId).stream().findFirst().orElse(null);
        if (defender == null) {
            return;
        }
        List<String> cands = new ArrayList<>();
        for (Permanent p : getAvailableAttackers(defender, game)) {
            cands.add(p.getId().toString());
        }
        List<String> chosen = new ArrayList<>();
        while (true) {
            List<Object> rows = new ArrayList<>();
            for (String c : cands) {
                if (!chosen.contains(c)) {
                    rows.add(Arrays.asList("attack", c));
                }
            }
            if (rows.isEmpty()) {
                break;
            }
            rows.add(Collections.singletonList("done_attack"));
            int pick = ask(game, Q_ATTACK, rows, chosen, null);
            if (pick < 0) {
                if (chosen.isEmpty()) {
                    super.selectAttackers(game, attackingPlayerId);
                    return;
                }
                break;
            }
            List<?> row = (List<?>) rows.get(pick);
            if (!"attack".equals(row.get(0))) {
                break;
            }
            chosen.add((String) row.get(1));
        }
        for (String id : chosen) {
            declareAttacker(UUID.fromString(id), defender, game, false);
        }
    }

    @Override
    public void selectBlockers(Ability source, Game game, UUID defendingPlayerId) {
        if (game.isSimulation()) {
            super.selectBlockers(source, game, defendingPlayerId);
            return;
        }
        // An illegal block makes the game ask again: then the AI blocks, then nobody does.
        String key = game.getTurnNum() + "|" + game.getTurnStepType();
        if (key.equals(blockKey)) {
            blockTries++;
        } else {
            blockKey = key;
            blockTries = 0;
        }
        if (blockTries == 1) {
            logger.info("MagicLP: illegal block, AI blocks instead (" + getName() + ")");
            super.selectBlockers(source, game, defendingPlayerId);
            return;
        }
        if (blockTries > 1) {
            return;
        }
        List<UUID> attackers = new ArrayList<>(game.getCombat().getAttackers());
        List<Permanent> blockers = getAvailableBlockers(game);
        List<String[]> pairs = new ArrayList<>();
        while (true) {
            Set<String> used = new HashSet<>();
            for (String[] p : pairs) {
                used.add(p[0]);
            }
            List<Object> rows = new ArrayList<>();
            for (Permanent b : blockers) {
                if (used.contains(b.getId().toString())) {
                    continue;
                }
                for (UUID a : attackers) {
                    if (b.canBlock(a, game)) {
                        rows.add(Arrays.asList("block", b.getId().toString(), a.toString()));
                    }
                }
            }
            if (rows.isEmpty()) {
                break;
            }
            rows.add(Collections.singletonList("done_block"));
            int pick = ask(game, Q_BLOCK, rows, null, pairs);
            if (pick < 0) {
                if (pairs.isEmpty()) {
                    super.selectBlockers(source, game, defendingPlayerId);
                    return;
                }
                break;
            }
            List<?> row = (List<?>) rows.get(pick);
            if (!"block".equals(row.get(0))) {
                break;
            }
            pairs.add(new String[]{(String) row.get(1), (String) row.get(2)});
        }
        for (String[] p : pairs) {
            declareBlocker(playerId, UUID.fromString(p[0]), UUID.fromString(p[1]), game);
        }
    }

    // --- mulligan ------------------------------------------------------------

    @Override
    public boolean chooseMulligan(Game game) {
        if (game.isSimulation()) {
            return super.chooseMulligan(game);
        }
        List<Object> rows = Arrays.asList(Collections.singletonList("keep"), Collections.singletonList("mulligan"));
        int pick = ask(game, Q_MULLIGAN, rows, null, null);
        return pick < 0 ? super.chooseMulligan(game) : pick == 1;
    }

    // --- the decision server -------------------------------------------------

    private int ask(Game game, int question, List<Object> rows, List<String> pendingAttacks, List<String[]> pendingBlocks) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("game", game.getId().toString());
        req.put("me", getName());
        req.put("question", question);
        req.put("rows", rows);
        req.put("land_drops", getLandsPlayed());
        if (pendingAttacks != null) {
            req.put("pending_attacks", pendingAttacks);
        }
        if (pendingBlocks != null) {
            List<Object> pb = new ArrayList<>();
            for (String[] p : pendingBlocks) {
                pb.add(Arrays.asList(p[0], p[1]));
            }
            req.put("pending_blocks", pb);
        }
        req.put("state", buildState(game));
        String line = GSON.toJson(req);
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Conn c = CONN.get();
                if (c == null) {
                    c = new Conn();
                    CONN.set(c);
                }
                String reply = c.call(line);
                JsonObject obj = GSON.fromJson(reply, JsonObject.class);
                int pick = obj.get("pick").getAsInt();
                if (pick < 0 || pick >= rows.size()) {
                    logger.warn("MagicLP: bad pick " + pick + " of " + rows.size());
                    return -1;
                }
                return pick;
            } catch (Exception e) {
                Conn c = CONN.get();
                if (c != null) {
                    c.close();
                }
                CONN.remove();
                logger.warn("MagicLP: decision server call failed (" + e + "), attempt " + attempt);
            }
        }
        return -1;
    }

    private static final class Conn {
        private final Socket socket;
        private final BufferedReader in;
        private final PrintWriter out;

        Conn() throws IOException {
            String addr = System.getenv().getOrDefault("MAGICLP_DECIDE", "127.0.0.1:17300");
            int colon = addr.lastIndexOf(':');
            socket = new Socket();
            socket.connect(new InetSocketAddress(addr.substring(0, colon), Integer.parseInt(addr.substring(colon + 1))), 5000);
            socket.setSoTimeout(60000);
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), false);
        }

        String call(String line) throws IOException {
            out.print(line);
            out.print('\n');
            out.flush();
            String reply = in.readLine();
            if (reply == null) {
                throw new IOException("decision server closed the connection");
            }
            return reply;
        }

        void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    // --- state, in the mage-bench bridge's get_game_state shape ---------------

    private Map<String, Object> buildState(Game game) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("turn", game.getTurnNum());
        PhaseStep step = game.getTurnStepType();
        s.put("step", step != null ? step.name() : null);
        Player active = game.getPlayer(game.getActivePlayerId());
        s.put("active_player", active != null ? active.getName() : null);

        List<Object> players = new ArrayList<>();
        for (Player p : game.getState().getPlayers().values()) {
            boolean me = p.getId().equals(playerId);
            Map<String, Object> pi = new LinkedHashMap<>();
            pi.put("name", p.getName());
            pi.put("is_you", me);
            pi.put("life", p.getLife());
            pi.put("hand_size", p.getHand().size());
            pi.put("library_size", p.getLibrary().size());
            if (me) {
                List<Object> hand = new ArrayList<>();
                for (Card c : p.getHand().getCards(game)) {
                    hand.add(card(c, game));
                }
                pi.put("hand", hand);
            }
            List<Object> bf = new ArrayList<>();
            for (Permanent perm : game.getBattlefield().getAllActivePermanents(p.getId())) {
                bf.add(permanent(perm, game));
            }
            pi.put("battlefield", bf);
            List<Object> gy = new ArrayList<>();
            for (Card c : p.getGraveyard().getCards(game)) {
                gy.add(card(c, game));
            }
            pi.put("graveyard", gy);
            List<Object> ex = new ArrayList<>();
            for (Card c : game.getExile().getCardsOwned(game, p.getId())) {
                Map<String, Object> ci = card(c, game);
                if (c.isFaceDown(game)) {
                    ci.put("face_down", true);
                }
                ex.add(ci);
            }
            pi.put("exile", ex);
            players.add(pi);
        }
        s.put("players", players);

        List<Object> stack = new ArrayList<>();
        for (StackObject so : game.getState().getStack()) {
            Map<String, Object> si = new LinkedHashMap<>();
            si.put("id", so.getId().toString());
            si.put("name", so.getName());
            if (so instanceof Spell) {
                si.put("kind", "spell");
            } else {
                AbilityType t = so instanceof StackAbility ? ((StackAbility) so).getAbilityType() : null;
                si.put("kind", t == AbilityType.TRIGGERED_NONMANA ? "triggered" : "activated");
                MageObject src = game.getObject(so.getSourceId());
                if (src != null) {
                    si.put("source_card", src.getName());
                }
            }
            Player controller = game.getPlayer(so.getControllerId());
            if (controller != null) {
                si.put("owner", controller.getName());
            }
            List<Object> targets = new ArrayList<>();
            if (so.getStackAbility() != null) {
                for (Target target : so.getStackAbility().getTargets()) {
                    for (UUID id : target.getTargets()) {
                        Map<String, Object> t = new LinkedHashMap<>();
                        t.put("id", id.toString());
                        MageObject o = game.getObject(id);
                        Player tp = game.getPlayer(id);
                        t.put("name", o != null ? o.getName() : tp != null ? tp.getName() : "");
                        targets.add(t);
                    }
                }
            }
            si.put("targets", targets);
            stack.add(si);
        }
        s.put("stack", stack);

        List<Object> combat = new ArrayList<>();
        if (game.getCombat() != null) {
            for (CombatGroup g : game.getCombat().getGroups()) {
                Map<String, Object> gi = new LinkedHashMap<>();
                List<Object> as = new ArrayList<>();
                for (UUID a : g.getAttackers()) {
                    as.add(Collections.singletonMap("id", a.toString()));
                }
                List<Object> bs = new ArrayList<>();
                for (UUID b : g.getBlockers()) {
                    bs.add(Collections.singletonMap("id", b.toString()));
                }
                gi.put("attackers", as);
                gi.put("blockers", bs);
                gi.put("blocked", g.getBlocked());
                UUID def = g.getDefenderId();
                Player dp = def != null ? game.getPlayer(def) : null;
                MageObject dobj = def != null && dp == null ? game.getObject(def) : null;
                gi.put("defending", dp != null ? dp.getName() : dobj != null ? dobj.getName() + "#" + def : null);
                combat.add(gi);
            }
        }
        s.put("combat", combat);
        return s;
    }

    private static Map<String, Object> card(Card c, Game game) {
        Map<String, Object> ci = new LinkedHashMap<>();
        ci.put("id", c.getId().toString());
        ci.put("name", c.getName());
        return ci;
    }

    private static Map<String, Object> permanent(Permanent perm, Game game) {
        Map<String, Object> pi = new LinkedHashMap<>();
        pi.put("id", perm.getId().toString());
        pi.put("name", perm.getName());
        pi.put("tapped", perm.isTapped());
        pi.put("mv", perm.getManaValue());
        boolean creature = perm.isCreature(game);
        pi.put("is_land", perm.isLand(game));
        pi.put("is_creature", creature);
        if (perm.getDamage() > 0) {
            pi.put("damage", perm.getDamage());
        }
        if (perm.getAttachedTo() != null) {
            pi.put("attached", true);
        }
        if (creature) {
            pi.put("power", perm.getPower().getValue());
            pi.put("toughness", perm.getToughness().getValue());
            pi.put("summoning_sick", perm.hasSummoningSickness());
        }
        Counters counters = perm.getCounters(game);
        if (perm.isPlaneswalker(game)) {
            pi.put("loyalty", counters != null ? counters.getCount("loyalty") : 0);
        }
        if (counters != null && !counters.isEmpty()) {
            Map<String, Integer> cm = new LinkedHashMap<>();
            for (Counter counter : counters.values()) {
                cm.put(counter.getName(), counter.getCount());
            }
            pi.put("counters", cm);
        }
        if (perm instanceof PermanentToken) {
            pi.put("token", true);
        }
        List<String> rules = new ArrayList<>();
        for (String r : perm.getRules(game)) {
            rules.add(r.replaceAll("<[^>]*>", ""));
        }
        pi.put("rules", rules);
        return pi;
    }
}
