package app.buddy.assistant;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** GitHub for Buddy's Linux tools. GitHub CLI owns credentials and supports multiple accounts. */
final class GitHub {
    enum Step { IDLE, INSTALLING, WAITING, FINISHING, ERROR }

    static volatile Step step = Step.IDLE;
    /** The active account's login, "" when signed out, null before the first check. */
    static volatile String login;
    static volatile List<String> accounts = Collections.emptyList();
    static volatile String code = "", error = "";
    private static Process process;
    private static Runnable listener;
    private static final Handler main = new Handler(Looper.getMainLooper());
    static final Object COPILOT_SYNC_LOCK = new Object();

    private GitHub() { }

    static void setListener(Runnable l) { listener = l; }

    private static void changed() {
        main.post(() -> {
            Runnable l = listener;
            if (l != null) l.run();
        });
    }

    /** Refresh the complete account list without exposing tokens to the Android layer. */
    static void refresh(Context c) {
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            try {
                String out = Linux.exec(app, "command -v gh >/dev/null && gh auth status --hostname github.com --json hosts "
                        + "--jq '[.hosts[\\"github.com\\"][] | {login, active}]' 2>/dev/null", 60);
                int marker = out.lastIndexOf("[exit ");
                if (marker < 0 || !out.substring(marker).contains("[exit 0]")) {
                    accounts = Collections.emptyList();
                    login = "";
                } else {
                    // Ask gh/jq to return only public account identifiers and the active flag. Never
                    // read credential/token fields into the Android process.
                    JSONArray list = new JSONArray(out.substring(0, marker).trim());
                    ArrayList<String> found = new ArrayList<>();
                    String active = "";
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject item = list.optJSONObject(i);
                        if (item == null) continue;
                        String user = item.optString("login", "");
                        if (user.matches("[A-Za-z0-9-]+") && !found.contains(user)) found.add(user);
                        if (item.optBoolean("active", false)) active = user;
                    }
                    accounts = Collections.unmodifiableList(found);
                    login = active;
                }
            } catch (Exception e) {
                accounts = Collections.emptyList();
                login = "";
            }
            changed();
            Account.COPILOT.refresh(app);
        }, "github-status").start();
    }

    static synchronized void signIn(Context c) {
        if (step == Step.INSTALLING || step == Step.WAITING || step == Step.FINISHING) return;
        final Context app = c.getApplicationContext();
        if (Account.COPILOT.busy()) {
            error = app.getString(R.string.github_copilot_busy);
            step = Step.ERROR;
            changed();
            return;
        }
        step = Step.INSTALLING;
        code = "";
        error = "";
        changed();
        new Thread(() -> {
            try {
                String inst = Linux.exec(app, "command -v gh >/dev/null && command -v git >/dev/null || "
                        + Linux.apk(240) + "add -q git github-cli 2>&1; "
                        + "command -v gh >/dev/null && echo HAVE_GH", 600);
                if (!inst.contains("HAVE_GH")) throw new Exception(Linux.lockNote(app, tail(inst)));
                Process p = Linux.builder(app, "/bin/sh", "-c",
                        "gh auth login --web -h github.com -p https --skip-ssh-key 2>&1").start();
                synchronized (GitHub.class) { process = p; }
                StringBuilder out = new StringBuilder();
                Pattern codeRe = Pattern.compile("one-time code: ([A-Z0-9]{4}-[A-Z0-9]{4})");
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    for (String line; (line = r.readLine()) != null; ) {
                        out.append(line).append('\n');
                        Matcher m = codeRe.matcher(line);
                        if (m.find()) {
                            code = m.group(1);
                            step = Step.WAITING;
                            changed();
                        }
                    }
                }
                int exit = p.waitFor();
                if (step == Step.IDLE) return;
                if (exit != 0) throw new Exception(tail(out.toString()));
                step = Step.FINISHING;
                changed();
                setupGitIdentity(app);
                step = Step.IDLE;
                Account.COPILOT.refresh(app);
                refresh(app);
            } catch (Exception e) {
                if (step == Step.IDLE) return;
                error = String.valueOf(e.getMessage());
                step = Step.ERROR;
                changed();
                Account.COPILOT.refresh(app);
                refresh(app);
            } finally {
                synchronized (GitHub.class) { process = null; }
            }
        }, "github-login").start();
    }

    /** Switch gh and git's author identity together, so commits use the selected account. */
    static void switchAccount(Context c, String user) {
        if (!validLogin(user)) return;
        runAccountChange(c, "gh auth switch --hostname github.com --user '" + user + "'", "github-switch");
    }

    /** Remove only the chosen login; other saved GitHub accounts remain connected. */
    static void removeAccount(Context c, String user) {
        if (!validLogin(user)) return;
        runAccountChange(c, "gh auth logout --hostname github.com --user '" + user + "'", "github-remove");
    }

    /** Compatibility with the former single-account sign-out action. */
    static void signOut(Context c) {
        String active = login;
        if (validLogin(active)) removeAccount(c, active);
    }

    static boolean isBusy() {
        return step == Step.INSTALLING || step == Step.WAITING || step == Step.FINISHING;
    }

    private static boolean validLogin(String user) {
        return user != null && user.matches("[A-Za-z0-9-]+");
    }

    private static void runAccountChange(Context c, String command, String threadName) {
        final Context app = c.getApplicationContext();
        synchronized (GitHub.class) {
            if (step == Step.INSTALLING || step == Step.WAITING || step == Step.FINISHING) return;
            if (Account.COPILOT.busy()) {
                step = Step.ERROR;
                error = app.getString(R.string.github_copilot_busy);
                changed();
                return;
            }
            step = Step.FINISHING;
            error = "";
        }
        changed();
        new Thread(() -> {
            try {
                String out;
                synchronized (COPILOT_SYNC_LOCK) {
                    out = Linux.exec(app, command + " && "
                        + "active=$(gh auth status --hostname github.com --json hosts --jq "
                        + "'[.hosts[\"github.com\"][]? | select(.active) | .login][0] // empty' 2>/dev/null || true); "
                        + "if [ -n \"$active\" ]; then "
                        + "gh auth setup-git -h github.com >/dev/null 2>&1 || true; "
                        + "u=$(gh api user 2>/dev/null || true); l=$(printf '%s' \"$u\" | jq -r .login 2>/dev/null || true); "
                        + "if [ -n \"$l\" ] && [ \"$l\" = \"$active\" ]; then "
                        + "i=$(printf '%s' \"$u\" | jq -r .id); n=$(printf '%s' \"$u\" | jq -r '.name // .login'); "
                        + "git config --global user.name \"$n\" || true; "
                        + "git config --global user.email \"$i+$l@users.noreply.github.com\" || true; "
                        + "else git config --global --unset credential.https://github.com.helper 2>/dev/null || true; "
                        + "git config --global --unset credential.https://gist.github.com.helper 2>/dev/null || true; fi; "
                        + "else git config --global --unset credential.https://github.com.helper 2>/dev/null || true; "
                        + "git config --global --unset credential.https://gist.github.com.helper 2>/dev/null || true; fi && "
                        + copilotSyncCommand(), 90);
                }
                if (!out.contains("[exit 0]")) throw new Exception(tail(out));
                step = Step.IDLE;
                Account.COPILOT.refresh(app);
                refresh(app);
            } catch (Exception e) {
                error = String.valueOf(e.getMessage());
                step = Step.ERROR;
                changed();
                Account.COPILOT.refresh(app);
                refresh(app);
            }
        }, threadName).start();
    }

    /**
     * Copilot CLI prefers its own saved OAuth token over gh. When a GitHub account is active, remove
     * only Copilot's local login so it falls back to that account; with no active gh account, preserve
     * a standalone Copilot login. This never revokes Copilot's separate OAuth grant on GitHub.
     * Report the gh account only after its identity is verified.
     */
    static String copilotSyncCommand() {
        // Prefer the active GitHub CLI account. Keep a standalone Copilot login only when no gh account is active.
        return "command -v gh >/dev/null 2>&1 || { echo COPILOT_NO_GH; exit 0; }; "
                + "status=$(gh auth status --hostname github.com --json hosts 2>/dev/null) || exit 1; "
                + "active=$(printf '%s' \"$status\" | jq -r "
                + "'[.hosts[\"github.com\"][]? | select(.active) | .login][0] // empty') || exit 1; "
                + "if [ -n \"$active\" ]; then "
                + "f=/root/.copilot/config.json; if [ -s \"$f\" ]; then "
                + "sed '/^[[:space:]]*\\/\\//d' \"$f\" | jq 'del(.authTokens, .loggedInUsers, .lastLoggedInUser)' > \"$f.new\" "
                + "|| { rm -f \"$f.new\"; exit 1; }; "
                + "chmod 600 \"$f.new\" && mv \"$f.new\" \"$f\" || { rm -f \"$f.new\"; exit 1; }; fi; "
                + "actual=$(gh api user --jq .login 2>/dev/null) || exit 1; "
                + "[ \"$actual\" = \"$active\" ] || exit 1; echo COPILOT_GH=$actual; "
                + "else echo COPILOT_NO_GH; fi";
    }

    private static void setupGitIdentity(Context c) throws Exception {
        String out;
        synchronized (COPILOT_SYNC_LOCK) {
            out = Linux.exec(c, "gh auth setup-git -h github.com && u=$(gh api user) && "
                + "l=$(echo \"$u\" | jq -r .login) && i=$(echo \"$u\" | jq -r .id) && "
                + "n=$(echo \"$u\" | jq -r '.name // .login') && "
                + "git config --global user.name \"$n\" && "
                + "git config --global user.email \"$i+$l@users.noreply.github.com\" && "
                + "git config --global init.defaultBranch main && " + copilotSyncCommand(), 60);
        }
        if (!out.contains("[exit 0]")) throw new Exception(tail(out));
    }

    static synchronized void cancel() {
        step = Step.IDLE;
        if (process != null) process.destroy();
        changed();
    }

    private static String tail(String s) {
        s = s.replace("[exit 1]", "").trim();
        return s.length() > 400 ? s.substring(s.length() - 400) : s;
    }
}
