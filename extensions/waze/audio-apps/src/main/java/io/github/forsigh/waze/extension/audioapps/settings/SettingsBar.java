package io.github.forsigh.waze.extension.audioapps.settings;

import android.app.Activity;
import android.content.Intent;
import io.github.forsigh.waze.extension.audioapps.Brand;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The "Forsigh Patches" row inside Waze's own settings list.
 *
 * <p>Waze builds that list as a scrolling column of plain rows - icon, title, right decoration, and a
 * hairline between them - so a real row can be inserted instead of a bar pinned over the screen. The
 * row scrolls with the list, sits exactly where Waze would put one of its own, and cannot cover the
 * entry above or below it. It goes directly beneath {@code Privacy}.
 *
 * <p>The list is rebuilt every time the settings screen opens, so the insert runs from a layout
 * listener and re-checks itself instead of trusting a single pass.
 */
public final class SettingsBar {

    private static final String TAG = "ForsighSettingsBar";
    private static final String TITLE = Brand.NAME;
    /**
     * Where the row goes, in order of preference. "Privacy" is the intended neighbour; the others only
     * matter if Waze renames or reorders that screen, where the alternative is the row silently not
     * existing at all.
     */
    private static final String[] ANCHORS = {"Privacy", "About", "Account and login"};

    private SettingsBar() {
    }

    /** Called from SettingsNavHostFragment.onViewCreated with the settings screen's own root view. */
    public static void attachFromView(final View settingsView) {
        try {
            if (settingsView == null || !(settingsView.getContext() instanceof Activity)) {
                return;
            }
            final Activity activity = (Activity) settingsView.getContext();
            android.util.Log.d("ForsighBar", "attachFromView view=" + settingsView.getClass().getName()
                    + " children=" + (settingsView instanceof android.view.ViewGroup
                    ? ((android.view.ViewGroup) settingsView).getChildCount() : -1)
                    + " activity=" + activity.getClass().getName());
            install(settingsView);
            final View observed = settingsView;
            settingsView.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
                @Override
                public void onGlobalLayout() {
                    install(observed);
                }
            });
            settingsView.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    install(v);
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    remove(activity);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** Compatibility with the older window-focus hook: insertion is layout-driven now. */
    public static void attach(Activity activity) {
        try {
            if (activity == null || activity.isFinishing()) {
                return;
            }
            install(activity.findViewById(android.R.id.content));
        } catch (Throwable ignored) {
        }
    }

    public static void detach(Activity activity) {
        remove(activity);
    }

    // ------------------------------------------------------------------ insertion

    /**
     * Inserts the row beneath Privacy once the list exists; a no-op while it is already there.
     *
     * <p>Waze nests its rows: the scrolling LinearLayout holds one group per section, and each group
     * holds the rows. So the insert finds the Privacy text wherever it lives, walks up to its row and
     * to that row's group, and lands immediately after it - inside the same section, not at the bottom.
     */
    private static void install(View settingsView) {
        try {
            if (settingsView == null) {
                return;
            }
            if (findTagged(settingsView, TAG) != null) {
                return;
            }
            // Text anchors first (they guarantee placement next to a known row), then the list
            // container itself. The text path only works in the language Waze was read in, so a
            // Polish or German phone used to get no row at all - the container path does not care
            // what the rows say.
            View style = anchorRow(settingsView);
            if (style == null) {
                // The drawer's own list: sit right under the Settings item, so the entry reads as a
                // child of Settings rather than something bolted onto the end of the menu. The
                // content description is an identifier, not a translation.
                style = rowByDescription(settingsView, "MAIN_MENU_ACTIONS_SETTINGS");
            }
            ViewGroup group = style != null && style.getParent() instanceof ViewGroup
                    ? (ViewGroup) style.getParent() : null;
            int index = group != null ? group.indexOfChild(style) : -1;
            if (group == null) {
                group = rowContainer(settingsView);
                if (group != null) {
                    // If the list is the drawer, sit directly under its Settings item instead of at
                    // the very end of the menu.
                    int anchorIndex = indexOfDescription(group, "MAIN_MENU_ACTIONS_SETTINGS");
                    index = anchorIndex >= 0 ? anchorIndex : group.getChildCount() - 1;
                    style = group.getChildAt(index);
                }
            }
            if (group == null) {
                if (pinToHost(settingsView)) {
                    android.util.Log.d("ForsighBar", "pinned bar to host "
                            + settingsView.getClass().getName());
                    return;
                }
                android.util.Log.d("ForsighBar", "no container under " + settingsView.getClass().getName());
                return;
            }
            android.util.Log.d("ForsighBar", "insert into " + group.getClass().getName()
                    + " children=" + group.getChildCount() + " index=" + index);
            View styled = style != null ? style : settingsView;
            group.addView(hairline(styled), index + 1);
            group.addView(buildRow(settingsView, styled), index + 2);
        } catch (Throwable ignored) {
            // A settings screen that cannot host the row must still open.
        }
    }

    /**
     * Last resort: the settings screen is a frame (the nav host's container) whose content is not a
     * plain LinearLayout list - a Recycler inside it, typically. Pin the bar to the bottom of that
     * frame and pad the content so nothing hides behind it.
     */
    private static boolean pinToHost(View host) {
        if (!(host instanceof FrameLayout)) {
            return false;
        }
        final FrameLayout frame = (FrameLayout) host;
        View style = frame.getChildCount() > 0 ? frame.getChildAt(0) : host;
        final View bar = buildRow(host, style);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.BOTTOM;
        frame.addView(bar, params);
        bar.post(new Runnable() {
            @Override
            public void run() {
                int height = bar.getHeight();
                View content = frame.getChildCount() > 1 ? frame.getChildAt(0) : null;
                if (content != null && height > 0) {
                    content.setPadding(content.getPaddingLeft(), content.getPaddingTop(),
                            content.getPaddingRight(), height);
                }
            }
        });
        return true;
    }

    /** Index of a direct child carrying [description], or -1. */
    private static int indexOfDescription(ViewGroup group, String description) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            CharSequence value = child.getContentDescription();
            if (value != null && description.contentEquals(value)) {
                return i;
            }
        }
        return -1;
    }

    /** Finds a row by its content description - an identifier Waze does not translate. */
    private static View rowByDescription(View root, String description) {
        if (description.equals(root.getContentDescription() != null
                ? root.getContentDescription().toString() : "")) {
            return root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = rowByDescription(group.getChildAt(i), description);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /** The row whose style we copy: the anchor text found by language, or any row-like child. */
    private static View anchorRow(View settingsView) {
        for (String anchor : ANCHORS) {
            TextView text = firstText(settingsView, anchor);
            if (text != null && text.getParent() instanceof View) {
                return (View) text.getParent();
            }
        }
        return null;
    }

    /**
     * The vertical list that holds the settings rows, found by shape rather than by words: a
     * vertical LinearLayout with several children of which at least two are clickable. The deepest
     * such list wins, so a nested section beats the outer scroll content.
     */
    private static ViewGroup rowContainer(View view) {
        ViewGroup[] best = new ViewGroup[1];
        int[] bestRows = new int[1];
        scanLists(view, best, bestRows);
        return best[0];
    }

    private static void scanLists(View view, ViewGroup[] best, int[] bestRows) {
        if (!(view instanceof ViewGroup)) {
            return;
        }
        ViewGroup group = (ViewGroup) view;
        if (insideDrawer(group)) {
            return;
        }
        if (isRowList(group)) {
            int rows = clickableChildren(group);
            if (rows >= bestRows[0]) {
                best[0] = group;
                bestRows[0] = rows;
            }
        }
        for (int i = 0; i < group.getChildCount(); i++) {
            scanLists(group.getChildAt(i), best, bestRows);
        }
    }

    /**
     * True when [view] sits inside the navigation drawer. The drawer is also a vertical list of
     * clickable rows, so without this the row lands in the drawer instead of the settings screen.
     * Matched by class name: the drawer type is not part of the public API surface we compile
     * against.
     */
    private static boolean insideDrawer(View view) {
        View current = view;
        while (current != null) {
            String name = current.getClass().getName();
            if (name.contains("DrawerLayout") || name.contains("NavigationView")) {
                return true;
            }
            current = current.getParent() instanceof View ? (View) current.getParent() : null;
        }
        return false;
    }

    private static boolean isRowList(ViewGroup group) {
        if (!(group instanceof LinearLayout)) {
            return false;
        }
        if (((LinearLayout) group).getOrientation() != LinearLayout.VERTICAL) {
            return false;
        }
        return group.getChildCount() >= 3 && clickableChildren(group) >= 2;
    }

    private static int clickableChildren(ViewGroup group) {
        int count = 0;
        for (int i = 0; i < group.getChildCount(); i++) {
            if (isClickable(group.getChildAt(i))) {
                count++;
            }
        }
        return count;
    }

    private static boolean isClickable(View view) {
        if (view.isClickable()) {
            return true;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (isClickable(group.getChildAt(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Depth-first search for the first TextView carrying [text]. */
    private static TextView firstText(View view, String text) {
        if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) {
            return (TextView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView found = firstText(group.getChildAt(i), text);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static View findTagged(View view, Object tag) {
        if (tag.equals(view.getTag())) {
            return view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findTagged(group.getChildAt(i), tag);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static void remove(Activity activity) {
        try {
            ViewGroup root = activity == null ? null : activity.findViewById(android.R.id.content);
            if (root == null) {
                return;
            }
            for (final String tag : new String[]{TAG, TAG.concat(":line")}) {
                View found = findTagged(root, tag);
                while (found != null) {
                    if (found.getParent() instanceof ViewGroup) {
                        ((ViewGroup) found.getParent()).removeView(found);
                    }
                    found = findTagged(root, tag);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** First TextView inside a row: the title of that row. */
    private static TextView titleOf(View row) {
        if (!(row instanceof ViewGroup)) {
            return null;
        }
        ViewGroup group = (ViewGroup) row;
        for (int i = 0; i < group.getChildCount(); i++) {
            if (group.getChildAt(i) instanceof TextView) {
                return (TextView) group.getChildAt(i);
            }
        }
        return null;
    }

    private static ImageView iconOf(View row) {
        if (!(row instanceof ViewGroup)) {
            return null;
        }
        ViewGroup group = (ViewGroup) row;
        for (int i = 0; i < group.getChildCount(); i++) {
            if (group.getChildAt(i) instanceof ImageView) {
                return (ImageView) group.getChildAt(i);
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ the row itself

    /**
     * Mirrors the anchor row: the same height, side padding, icon slot, title typeface and colour,
     * and a right decoration. Measured from the live row, so a Waze redesign drags this along with
     * it instead of leaving a foreign-looking entry behind.
     */
    private static View buildRow(View settingsView, View anchorRow) {
        final Activity activity = (Activity) anchorRow.getContext();

        LinearLayout row = new LinearLayout(activity);
        row.setTag(TAG);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setClickable(true);
        row.setFocusable(true);
        if (anchorRow.getHeight() > 0) {
            row.setMinimumHeight(anchorRow.getHeight());
        }
        Drawable background = copyBackground(anchorRow);
        if (background != null) {
            row.setBackground(background);
        }

        ImageView anchorIcon = iconOf(anchorRow);
        TextView anchorTitle = titleOf(anchorRow);
        int side = anchorIcon != null && anchorIcon.getLeft() > 0 ? anchorIcon.getLeft() : dip(activity, 14);
        int iconSize = anchorIcon != null && anchorIcon.getWidth() > 0
                ? anchorIcon.getWidth() : dip(activity, 40);
        int gap = anchorIcon != null && anchorTitle != null
                ? Math.max(anchorTitle.getLeft() - anchorIcon.getRight(), dip(activity, 8))
                : dip(activity, 16);
        row.setPadding(side, 0, side, 0);

        // The GitHub avatar, drawn in the same slot as Waze's own icons.
        ImageView badge = new ImageView(activity);
        badge.setImageDrawable(Brand.avatarDrawable(activity));
        badge.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(iconSize, iconSize);
        badgeParams.rightMargin = gap;
        row.addView(badge, badgeParams);

        TextView title = new TextView(activity);
        title.setText(TITLE);
        if (anchorTitle != null) {
            title.setTextSize(TypedValue.COMPLEX_UNIT_PX, anchorTitle.getTextSize());
            title.setTextColor(anchorTitle.getCurrentTextColor());
            title.setTypeface(anchorTitle.getTypeface());
            title.setEllipsize(anchorTitle.getEllipsize());
            title.setMaxLines(anchorTitle.getMaxLines());
        } else {
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        }
        row.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        FrameLayout decor = new FrameLayout(activity);
        TextView chevron = new TextView(activity);
        chevron.setText("\u203A");
        chevron.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        chevron.setTextColor(anchorTitle != null ? anchorTitle.getCurrentTextColor() : Color.WHITE);
        chevron.setGravity(Gravity.CENTER);
        decor.addView(chevron, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        row.addView(decor, new LinearLayout.LayoutParams(dip(activity, 32),
                ViewGroup.LayoutParams.MATCH_PARENT));

        // Hand the host's own colours over: the panel then paints itself with Waze's palette instead
        // of its own idea of white and grey.
        final Intent intent = Brand.carry(new Intent(),
                Brand.paletteFor(activity, settingsView, anchorRow, anchorTitle));
        intent.setClassName(activity,
                "io.github.forsigh.waze.extension.audioapps.settings.ForsighSettingsActivity");
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                activity.startActivity(intent);
            }
        });
        row.setContentDescription(TITLE);
        return row;
    }

    /** The hairline Waze draws between rows, copied so the insert does not read as a gap. */
    private static View hairline(View anchorRow) {
        Activity activity = (Activity) anchorRow.getContext();
        View line = new View(activity);
        line.setTag(TAG.concat(":line"));
        int height = Math.max(1, Math.round(activity.getResources().getDisplayMetrics().density));
        View separator = null;
        try {
            ViewGroup parent = (ViewGroup) anchorRow.getParent();
            int id = activity.getResources().getIdentifier("settingsViewSeparator", "id",
                    activity.getPackageName());
            for (int i = 0; id != 0 && i < parent.getChildCount(); i++) {
                if (parent.getChildAt(i).getId() == id) {
                    separator = parent.getChildAt(i);
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        if (separator != null) {
            height = Math.max(separator.getHeight(), height);
            Drawable background = copyBackground(separator);
            if (background != null) {
                line.setBackground(background);
            }
        }
        line.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height));
        return line;
    }

    private static Drawable copyBackground(View view) {
        try {
            Drawable background = view.getBackground();
            if (background == null) {
                return null;
            }
            android.graphics.drawable.Drawable.ConstantState state = background.getConstantState();
            return state == null ? background : state.newDrawable().mutate();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int dip(Activity activity, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                activity.getResources().getDisplayMetrics()));
    }
}
