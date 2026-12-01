package com.kvartet.webplayer;

/** Связка между WebView (MainActivity) и сервисом со шторкой. Только главный поток. */
public final class PlayerBridge {

    public static final class State {
        public String title = "";
        public String artist = "";
        public String artUrl = "";
        public boolean playing;
        public double duration = -1; // секунды
        public double position = -1; // секунды
    }

    public interface Controller {
        void sendAction(String action, double arg);
    }

    public interface Listener {
        void onState(State state);
    }

    private static Controller controller;
    private static Listener listener;
    private static State last = new State();

    private PlayerBridge() {}

    public static void setController(Controller c) { controller = c; }

    public static void setListener(Listener l) { listener = l; }

    public static State lastState() { return last; }

    public static void publish(State s) {
        last = s;
        if (listener != null) listener.onState(s);
    }

    public static void send(String action) { send(action, 0); }

    public static void send(String action, double arg) {
        if (controller != null) controller.sendAction(action, arg);
    }
}
