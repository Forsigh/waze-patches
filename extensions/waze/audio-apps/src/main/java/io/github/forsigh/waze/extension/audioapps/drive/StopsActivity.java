package io.github.forsigh.waze.extension.audioapps.drive;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Several stops: add places (search by address, or "lat, lon"), order them by hand or let the shortest
 * order be found, then start one trip through all of them. During a drive the screen shows the stops
 * still to come after Waze's current stop, and edits them live.
 */
public final class StopsActivity extends DriveScreen {
    /** The list on screen: the plan before leaving, the queue of the current drive while guided. */
    private final List<Stops.Stop> stops = new ArrayList<>();
    private boolean live;
    private boolean keepLast = true;

    @Override
    protected String title() {
        return T.t("Several stops");
    }

    @Override
    protected void onResume() {
        super.onResume();
        rebuild();
    }

    @Override
    protected void build() {
        live = Stops.guiding();
        stops.clear();
        stops.addAll(live ? Stops.queue() : Stops.plan());
        if (live) buildLive();
        else buildPlan();
    }

    /** During a drive: Waze's stop, the stops coming after it, the destination. */
    private void buildLive() {
        section(T.t("Stops"));
        Stops.Stop now = Stops.current();
        if (now != null) infoRow(T.t("Current stop"), now.name);
        for (int i = 0; i < stops.size(); i++) stopRow(i);
        String dest = DriveNav.currentDestinationName();
        if (!dest.isEmpty()) infoRow(T.t("Destination"), dest);
        note(T.t("Waze guides to one stop at a time: the next one is added to the route as soon as the current stop is done."));
        linkRow(T.t("Add a stop"), T.t("Address, place or \"lat, lon\""), new Runnable() {
            @Override
            public void run() {
                search();
            }
        });
        if (stops.size() >= 2) {
            linkRow(T.t("Shortest order"), T.t("Reorders the stops for the shortest drive from here."), new Runnable() {
                @Override
                public void run() {
                    Location f = Drive.fix;
                    Stops.Stop from = Stops.current();
                    double la = from != null && !Double.isNaN(from.lat) ? from.lat : f != null ? f.getLatitude() : stops.get(0).lat;
                    double lo = from != null && !Double.isNaN(from.lon) ? from.lon : f != null ? f.getLongitude() : stops.get(0).lon;
                    store(Stops.optimise(stops, la, lo, false));
                    rebuild();
                }
            });
        }
        section(T.t("Guidance"));
        linkRow(T.t("Stop the guidance"), "", new Runnable() {
            @Override
            public void run() {
                Stops.finish("stopped by the driver");
                rebuild();
            }
        });
    }

    /** Before leaving: the places of the trip, their order, then one start. */
    private void buildPlan() {
        boolean driving = Stops.navigating();
        section(T.t("Stops"));
        if (stops.isEmpty()) note(T.t("No stop yet. Add the places of your trip."));
        for (int i = 0; i < stops.size(); i++) stopRow(i);
        linkRow(T.t("Add a stop"), T.t("Address, place or \"lat, lon\""), new Runnable() {
            @Override
            public void run() {
                search();
            }
        });

        section(T.t("Order"));
        if (!driving) {
            LinearLayout keep = shell(T.t("Last stop is the destination"), keepLast ? T.t("On") : T.t("Off"));
            keep.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    keepLast = !keepLast;
                    rebuild();
                }
            });
        }
        final boolean fixedEnd = keepLast && !driving;
        linkRow(T.t("Shortest order"), T.t("Reorders the stops for the shortest drive from here."), new Runnable() {
            @Override
            public void run() {
                Location f = Drive.fix;
                double la = f != null ? f.getLatitude() : (stops.isEmpty() ? 0 : stops.get(0).lat);
                double lo = f != null ? f.getLongitude() : (stops.isEmpty() ? 0 : stops.get(0).lon);
                store(Stops.optimise(stops, la, lo, fixedEnd));
                rebuild();
            }
        });

        if (!stops.isEmpty()) {
            section(T.t("Guidance"));
            linkRow(T.t("Start the trip"), driving ? T.t("Stops are added to the current trip.")
                    : T.t("The last stop becomes the destination."), new Runnable() {
                @Override
                public void run() {
                    Stops.startTrip(getApplicationContext(), new ArrayList<>(stops));
                    finish();
                }
            });
            linkRow(T.t("Remove every stop"), "", new Runnable() {
                @Override
                public void run() {
                    store(new ArrayList<Stops.Stop>());
                    rebuild();
                }
            });
        }
    }

    /** Saves the list on screen where it belongs. */
    private void store(List<Stops.Stop> list) {
        if (live && !onScreenIsCurrent()) {
            // Waze took the next stop meanwhile: the edit was made on an old list, show the new one
            rebuild();
            return;
        }
        stops.clear();
        stops.addAll(list);
        if (live) Stops.saveQueue(stops);
        else Stops.savePlan(stops);
    }

    /** True while the live queue is still the list on screen (same stops, same order). */
    private boolean onScreenIsCurrent() {
        List<Stops.Stop> q = Stops.queue();
        if (q.size() != stops.size()) return false;
        for (int i = 0; i < q.size(); i++) if (q.get(i) != stops.get(i)) return false;
        return true;
    }

    private void stopRow(final int i) {
        Stops.Stop s = stops.get(i);
        LinearLayout row = shell((i + 1) + ". " + s.name, String.format(Locale.ROOT, "%.5f, %.5f", s.lat, s.lon));
        row.addView(button("↑", new Runnable() {
            @Override
            public void run() {
                if (i > 0) swap(i, i - 1);
            }
        }));
        row.addView(button("↓", new Runnable() {
            @Override
            public void run() {
                if (i < stops.size() - 1) swap(i, i + 1);
            }
        }));
        row.addView(button("✕", new Runnable() {
            @Override
            public void run() {
                List<Stops.Stop> l = new ArrayList<>(stops);
                l.remove(i);
                store(l);
                rebuild();
            }
        }));
    }

    private void swap(int a, int b) {
        List<Stops.Stop> l = new ArrayList<>(stops);
        Stops.Stop t = l.get(a);
        l.set(a, l.get(b));
        l.set(b, t);
        store(l);
        rebuild();
    }

    private TextView button(String label, final Runnable action) {
        TextView b = text(label, 20, palette.accent, true);
        b.setGravity(Gravity.CENTER);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                action.run();
            }
        });
        return b;
    }

    private void search() {
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        new AlertDialog.Builder(this, dialogTheme())
                .setTitle(T.t("Add a stop"))
                .setView(input)
                .setPositiveButton(T.t("Search"), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        find(input.getText().toString().trim());
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void find(final String query) {
        if (query.isEmpty()) return;
        double[] ll = parseLatLon(query);
        if (ll != null) {
            add(new Stops.Stop(query, ll[0], ll[1]));
            return;
        }
        if (!Geocoder.isPresent()) {
            note(T.t("No address search on this phone: type \"lat, lon\"."));
            return;
        }
        final Geocoder geo = new Geocoder(this, T.locale());
        Drive.io(new Runnable() {
            @Override
            public void run() {
                List<Address> found = null;
                try {
                    Location f = Drive.fix;
                    if (f != null) {
                        // near the car first: a street name exists in many towns
                        found = geo.getFromLocationName(query, 5, f.getLatitude() - 1.5, f.getLongitude() - 2,
                                f.getLatitude() + 1.5, f.getLongitude() + 2);
                    }
                    if (found == null || found.isEmpty()) found = geo.getFromLocationName(query, 5);
                } catch (Throwable t) {
                    Drive.log("stops: search failed " + t.getClass().getSimpleName());
                }
                final List<Address> result = found;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        pick(query, result);
                    }
                });
            }
        });
    }

    private void pick(final String query, final List<Address> result) {
        if (isFinishing() || isDestroyed()) return;
        try {
            if (result == null || result.isEmpty()) {
                new AlertDialog.Builder(this, dialogTheme()).setMessage(T.t("Nothing found.")).setPositiveButton(android.R.string.ok, null).show();
                return;
            }
            final String[] labels = new String[result.size()];
            for (int i = 0; i < labels.length; i++) labels[i] = label(result.get(i), query);
            new AlertDialog.Builder(this, dialogTheme())
                    .setTitle(query)
                    .setItems(labels, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int which) {
                            Address a = result.get(which);
                            add(new Stops.Stop(labels[which], a.getLatitude(), a.getLongitude()));
                        }
                    })
                    .show();
        } catch (Throwable ignored) {
        }
    }

    private void add(Stops.Stop s) {
        if (live) {
            Stops.addStop(s, false);
        } else {
            List<Stops.Stop> l = new ArrayList<>(stops);
            l.add(s);
            store(l);
        }
        rebuild();
    }

    private static String label(Address a, String fallback) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i <= a.getMaxAddressLineIndex() && i < 2; i++) {
            String line = a.getAddressLine(i);
            if (line != null && !line.isEmpty()) sb.append(sb.length() == 0 ? "" : ", ").append(line);
        }
        if (sb.length() == 0 && a.getFeatureName() != null) sb.append(a.getFeatureName());
        return sb.length() == 0 ? fallback : sb.toString();
    }

    /** "48.85, 2.35" or "48.85 2.35" → {lat, lon}; null otherwise (pure, for tests). */
    static double[] parseLatLon(String s) {
        String[] p = s.trim().split("[,;\\s]+");
        if (p.length != 2) return null;
        try {
            double la = Double.parseDouble(p[0]), lo = Double.parseDouble(p[1]);
            if (la < -90 || la > 90 || lo < -180 || lo > 180) return null;
            return new double[] {la, lo};
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
