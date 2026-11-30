package mage.server.headless;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import mage.cards.decks.Deck;
import mage.cards.decks.DeckCardLists;
import mage.cards.decks.importer.DeckImporter;
import mage.cards.repository.CardScanner;
import mage.cards.repository.RepositoryUtil;
import mage.constants.MultiplayerAttackOption;
import mage.constants.RangeOfInfluence;
import mage.game.Game;
import mage.game.GameOptions;
import mage.game.mulligan.MulliganType;
import mage.players.Player;
import mage.util.ThreadUtils;
import mage.game.match.Match;
import mage.game.match.MatchOptions;
import org.apache.log4j.AppenderSkeleton;
import org.apache.log4j.Level;
import org.apache.log4j.LogManager;
import org.apache.log4j.Logger;
import org.apache.log4j.spi.LoggingEvent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Plays MagicLP's player against XMage's AI in this JVM: no server, no clients, no observer.
 * <p>
 * Reads a schedule of JSON lines {game, pair, magiclp_deck, cpu_deck}, plays each game on a
 * thread pool and appends one JSON line per game to the results file:
 * {game, pair, magiclp_deck, cpu_deck, winner ("magiclp", "cpu", "draw" or null), turn, t, seconds}.
 * <p>
 * MagicLP chooses who starts in the even game of a pair, the AI in the odd game.
 * Run with the working directory Mage.Server, where the card database lives, and with
 * MAGICLP_DECIDE pointing at the decision server.
 * <p>
 * Usage: HeadlessMatch --schedule FILE --decks DIR --results FILE [--threads N] [--skill N]
 * [--cpu-skill N] [--timeout SECS] [--magiclp-class C] [--cpu-class C]
 */
public final class HeadlessMatch {

    private static final Logger logger = Logger.getLogger(HeadlessMatch.class);
    private static final Gson GSON = new Gson();
    /** Games XMage ended on a critical error and gave a "technical winner". */
    private static final Set<String> TECHNICAL = ConcurrentHashMap.newKeySet();

    private HeadlessMatch() {
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = new LinkedHashMap<>();
        opts.put("--threads", "2");
        opts.put("--skill", "1");
        opts.put("--cpu-skill", null);
        opts.put("--timeout", "900");
        opts.put("--magiclp-class", "mage.player.ai.MagicLPPlayer");
        opts.put("--cpu-class", "mage.player.ai.ComputerPlayerControllableProxy");
        opts.put("--log-level", "WARN");
        for (int i = 0; i + 1 < args.length; i += 2) {
            opts.put(args[i], args[i + 1]);
        }
        for (String required : new String[]{"--schedule", "--decks", "--results"}) {
            if (opts.get(required) == null) {
                System.err.println("missing " + required);
                System.exit(2);
            }
        }
        LogManager.getRootLogger().setLevel(Level.toLevel(opts.get("--log-level")));
        LogManager.getRootLogger().addAppender(new AppenderSkeleton() {
            @Override
            protected void append(LoggingEvent event) {
                String msg = String.valueOf(event.getMessage());
                int at = msg.indexOf("technical winner");
                int id = msg.lastIndexOf("- game ");
                if (at >= 0 && id >= 0) {
                    TECHNICAL.add(msg.substring(id + "- game ".length()).trim());
                }
            }

            @Override
            public void close() {
            }

            @Override
            public boolean requiresLayout() {
                return false;
            }
        });

        int threads = Integer.parseInt(opts.get("--threads"));
        int magiclpSkill = Integer.parseInt(opts.get("--skill"));
        int cpuSkill = opts.get("--cpu-skill") == null ? magiclpSkill : Integer.parseInt(opts.get("--cpu-skill"));
        long timeoutMs = Long.parseLong(opts.get("--timeout")) * 1000L;
        Path decks = Paths.get(opts.get("--decks"));
        Path results = Paths.get(opts.get("--results"));

        List<JsonObject> schedule = new ArrayList<>();
        try (BufferedReader in = Files.newBufferedReader(Paths.get(opts.get("--schedule")), StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                if (!line.trim().isEmpty()) {
                    schedule.add(GSON.fromJson(line, JsonObject.class));
                }
            }
        }

        long t0 = System.currentTimeMillis();
        RepositoryUtil.bootstrapLocalDb();
        CardScanner.scan();
        System.out.printf("cards loaded in %.1f s; %d games on %d threads, skill %d vs %d%n",
                (System.currentTimeMillis() - t0) / 1000.0, schedule.size(), threads, magiclpSkill, cpuSkill);

        Runner runner = new Runner(decks, results, magiclpSkill, cpuSkill, timeoutMs,
                Class.forName(opts.get("--magiclp-class")), Class.forName(opts.get("--cpu-class")));
        AtomicInteger threadNo = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            // XMage only runs game code on threads named GAME... (ThreadUtils.isRunGameThread)
            Thread t = new Thread(r, ThreadUtils.THREAD_PREFIX_GAME + " headless " + threadNo.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        for (JsonObject g : schedule) {
            pool.submit(() -> runner.play(g));
        }
        pool.shutdown();
        while (!pool.awaitTermination(60, TimeUnit.SECONDS)) {
            // keep waiting: each game has its own watchdog
        }
        System.out.printf("done: %d games in %.1f min%n", runner.finished.get(),
                (System.currentTimeMillis() - t0) / 60000.0);
        System.exit(0);
    }

    private static final class Runner {
        final Path decks;
        final Path results;
        final int magiclpSkill;
        final int cpuSkill;
        final long timeoutMs;
        final Class<?> magiclpClass;
        final Class<?> cpuClass;
        final AtomicInteger finished = new AtomicInteger();

        Runner(Path decks, Path results, int magiclpSkill, int cpuSkill, long timeoutMs,
               Class<?> magiclpClass, Class<?> cpuClass) {
            this.decks = decks;
            this.results = results;
            this.magiclpSkill = magiclpSkill;
            this.cpuSkill = cpuSkill;
            this.timeoutMs = timeoutMs;
            this.magiclpClass = magiclpClass;
            this.cpuClass = cpuClass;
        }

        void play(JsonObject g) {
            int gameNo = g.get("game").getAsInt();
            int pair = g.get("pair").getAsInt();
            String mDeck = g.get("magiclp_deck").getAsString();
            String cDeck = g.get("cpu_deck").getAsString();
            long start = System.currentTimeMillis();
            String winner = null;
            Integer turn = null;
            String error = null;
            try {
                Game game = newGame();
                // The AI copies its MatchPlayer into every simulation, so seat the players in a match
                Match match = newMatch();
                Player magiclp = newPlayer(magiclpClass, "MagicLP", magiclpSkill);
                Player cpu = newPlayer(cpuClass, "XMageAI", cpuSkill);
                Deck md = loadDeck(mDeck);
                Deck cd = loadDeck(cDeck);
                match.addPlayer(magiclp, md);
                match.addPlayer(cpu, cd);
                seat(game, magiclp, md);
                seat(game, cpu, cd);
                game.setGameOptions(new GameOptions());
                UUID chooser = gameNo % 2 == 0 ? magiclp.getId() : cpu.getId();

                Thread watchdog = new Thread(() -> {
                    try {
                        Thread.sleep(timeoutMs);
                        logger.warn("game " + gameNo + " timed out; ending it");
                        game.pause();
                        game.end();
                    } catch (InterruptedException ignored) {
                        // the game finished in time
                    }
                });
                watchdog.setDaemon(true);
                watchdog.start();
                try {
                    game.start(chooser);
                } finally {
                    watchdog.interrupt();
                }

                turn = game.getTurnNum();
                Player m = game.getPlayer(magiclp.getId());
                Player c = game.getPlayer(cpu.getId());
                if (System.currentTimeMillis() - start >= timeoutMs) {
                    error = "timeout";
                } else if (TECHNICAL.contains(game.getId().toString())) {
                    error = "critical error, technical winner "
                            + (game.getPlayer(magiclp.getId()).hasWon() ? "magiclp" : "cpu");
                } else if (m.hasWon() && !c.hasWon()) {
                    winner = "magiclp";
                } else if (c.hasWon() && !m.hasWon()) {
                    winner = "cpu";
                } else if (m.hasLost() && !c.hasLost()) {
                    winner = "cpu";
                } else if (c.hasLost() && !m.hasLost()) {
                    winner = "magiclp";
                } else {
                    winner = "draw";
                }
            } catch (Throwable e) {
                logger.error("game " + gameNo + " failed", e);
                error = e.toString();
            }
            double seconds = (System.currentTimeMillis() - start) / 1000.0;
            JsonObject row = new JsonObject();
            row.addProperty("game", gameNo);
            row.addProperty("pair", pair);
            row.addProperty("magiclp_deck", mDeck);
            row.addProperty("cpu_deck", cDeck);
            row.addProperty("winner", winner);
            row.addProperty("turn", turn);
            row.add("dir", null);
            row.addProperty("t", System.currentTimeMillis() / 1000);
            row.addProperty("seconds", Math.round(seconds * 10) / 10.0);
            row.addProperty("skill", cpuSkill);
            row.addProperty("max_nodes", Integer.getInteger("xmage.ai.maxNodes", 5000));
            if (error != null) {
                row.addProperty("error", error);
            }
            write(row);
            System.out.printf("game %d (pair %d): %s, turn %s, %.0f s%n", gameNo, pair,
                    error != null ? "no result (" + error + ")" : winner, turn, seconds);
            finished.incrementAndGet();
        }

        private synchronized void write(JsonObject row) {
            try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(results, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND))) {
                out.println(GSON.toJson(row));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        private Deck loadDeck(String label) throws Exception {
            StringBuilder errors = new StringBuilder();
            DeckCardLists lists = DeckImporter.importDeckFromFile(
                    decks.resolve(label + ".dck").toString(), errors, false);
            if (errors.length() > 0) {
                throw new IllegalStateException("deck " + label + ": " + errors);
            }
            return Deck.load(lists, false, false);
        }

        private static void seat(Game game, Player player, Deck deck) throws Exception {
            player.init(game);
            game.loadCards(deck.getCards(), player.getId());
            game.loadCards(deck.getSideboard(), player.getId());
            game.addPlayer(player, deck);
        }

        private static Game newGame() throws Exception {
            // TwoPlayerDuel lives in a plugin module, a runtime dependency of the server
            return (Game) Class.forName("mage.game.TwoPlayerDuel")
                    .getConstructor(MultiplayerAttackOption.class, RangeOfInfluence.class,
                            mage.game.mulligan.Mulligan.class, int.class, int.class, int.class)
                    .newInstance(MultiplayerAttackOption.LEFT, RangeOfInfluence.ALL,
                            MulliganType.GAME_DEFAULT.getMulligan(0), 40, 20, 7);
        }

        private static Match newMatch() throws Exception {
            MatchOptions options = new MatchOptions("headless", "Two Player Duel", false);
            options.setWinsNeeded(1);
            return (Match) Class.forName("mage.game.TwoPlayerMatch")
                    .getConstructor(MatchOptions.class).newInstance(options);
        }

        private static Player newPlayer(Class<?> cls, String name, int skill) throws Exception {
            return (Player) cls.getConstructor(String.class, RangeOfInfluence.class, int.class)
                    .newInstance(name, RangeOfInfluence.ALL, skill);
        }
    }
}
