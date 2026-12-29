package com.subhub.app.points;

import android.content.Context;
import android.content.res.ColorStateList;
import android.util.TypedValue;
import android.view.DragEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.ImageButton;
import android.widget.LinearLayout;

import androidx.core.view.ViewCompat;

import com.subhub.app.R;
import com.subhub.app.util.PageScrollView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Local row preview. The shop order changes only when the drop is accepted by the owning page. */
final class PointsShopOrder implements View.OnAttachStateChangeListener {
    private final PageScrollView viewport;
    private final LinearLayout list;
    private final List<String> expected;
    private final BooleanSupplier current;
    private final Consumer<List<String>> ordered;
    private final List<View> original = new ArrayList<>();
    private final Runnable scrollStep = this::scrollStep;
    private final int[] viewportLocation = new int[2];
    private final int[] listLocation = new int[2];
    private View dragged;
    private float pointerY;

    PointsShopOrder(PageScrollView viewport, LinearLayout list, List<String> expected,
            BooleanSupplier current, Consumer<List<String>> ordered) {
        this.viewport = viewport;
        this.list = list;
        this.expected = expected;
        this.current = current;
        this.ordered = ordered;
        list.addOnAttachStateChangeListener(this);
        if (list.isAttachedToWindow()) onViewAttachedToWindow(list);
    }

    void addHandle(View card, LinearLayout row, PointsRepository.Item item, int index) {
        Context context = row.getContext();
        ImageButton handle = new ImageButton(context);
        handle.setImageResource(R.drawable.ic_points_reorder);
        handle.setImageTintList(ColorStateList.valueOf(context.getColor(R.color.accent_text)));
        handle.setContentDescription(context.getString(R.string.points_reorder_item, item.title()));
        handle.setTag("points_reorder_item:" + item.id());
        handle.setClickable(false);
        handle.setFocusable(true);
        TypedValue ripple = new TypedValue();
        context.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true);
        handle.setBackgroundResource(ripple.resourceId);
        int side = PointsViews.dp(row, 48);
        row.addView(handle, new LinearLayout.LayoutParams(side, side));
        handle.setOnLongClickListener(view -> start(card));
        handle.setOnTouchListener(new View.OnTouchListener() {
            private final int slop = ViewConfiguration.get(context).getScaledTouchSlop();
            private float downY;

            @Override public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        downY = event.getY();
                        view.getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    case MotionEvent.ACTION_MOVE -> {
                        if (Math.abs(event.getY() - downY) > slop && start(card)) return true;
                    }
                    case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                            view.getParent().requestDisallowInterceptTouchEvent(false);
                    default -> { }
                }
                return false;
            }
        });
        if (index > 0) ViewCompat.addAccessibilityAction(handle, context.getString(R.string.points_move_item_up),
                (view, arguments) -> moveOne(index, index - 1));
        if (index + 1 < expected.size()) ViewCompat.addAccessibilityAction(handle,
                context.getString(R.string.points_move_item_down), (view, arguments) -> moveOne(index, index + 1));
    }

    @Override public void onViewAttachedToWindow(View view) { viewport.setOnDragListener(this::onDrag); }

    @Override public void onViewDetachedFromWindow(View view) {
        viewport.setOnDragListener(null);
        finish(true);
    }

    private boolean start(View row) {
        if (dragged != null || !current.getAsBoolean()) return false;
        original.clear();
        for (int i = 0; i < list.getChildCount(); i++) original.add(list.getChildAt(i));
        dragged = row;
        if (!viewport.startDragAndDrop(null, new View.DragShadowBuilder(row), this, 0)) {
            finish(false);
            return false;
        }
        row.setAlpha(.45f);
        return true;
    }

    private boolean onDrag(View view, DragEvent event) {
        if (event.getLocalState() != this || dragged == null) return false;
        switch (event.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED -> { return true; }
            case DragEvent.ACTION_DRAG_LOCATION -> {
                pointerY = event.getY();
                place();
                viewport.removeCallbacks(scrollStep);
                viewport.postOnAnimation(scrollStep);
            }
            case DragEvent.ACTION_DRAG_EXITED -> viewport.removeCallbacks(scrollStep);
            case DragEvent.ACTION_DROP -> {
                pointerY = event.getY();
                place();
                int movedFrom = original.indexOf(dragged);
                int movedTo = list.indexOfChild(dragged);
                boolean accepted = movedFrom != movedTo && moveOne(movedFrom, movedTo);
                finish(accepted);
                return accepted;
            }
            case DragEvent.ACTION_DRAG_ENDED -> finish(false);
            default -> { }
        }
        return true;
    }

    private void scrollStep() {
        if (dragged == null) return;
        int edge = Math.min(PointsViews.dp(viewport, 52), viewport.getHeight() / 4);
        int speed = 0;
        if (pointerY < edge) speed = -Math.round((edge - pointerY) / 4);
        else if (pointerY > viewport.getHeight() - edge)
            speed = Math.round((pointerY - viewport.getHeight() + edge) / 4);
        if (speed == 0 || !viewport.canScrollVertically(Integer.signum(speed))) return;
        viewport.scrollBy(0, speed);
        place();
        viewport.postOnAnimation(scrollStep);
    }

    private void place() {
        viewport.getLocationInWindow(viewportLocation);
        list.getLocationInWindow(listLocation);
        float y = pointerY + viewportLocation[1] - listLocation[1];
        int index = 0;
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            if (child == dragged) continue;
            if (y < (child.getTop() + child.getBottom()) / 2f) break;
            index++;
        }
        if (list.indexOfChild(dragged) == index) return;
        list.removeView(dragged);
        list.addView(dragged, index);
    }

    private boolean moveOne(int from, int to) {
        if (!current.getAsBoolean() || from < 0 || to < 0) return false;
        List<String> order = new ArrayList<>(expected);
        order.add(to, order.remove(from));
        ordered.accept(Collections.unmodifiableList(order));
        return true;
    }

    private void finish(boolean keepOrder) {
        viewport.removeCallbacks(scrollStep);
        if (dragged == null) return;
        dragged.setAlpha(1f);
        dragged = null;
        if (!keepOrder && list.isAttachedToWindow()) {
            for (int i = 0; i < original.size(); i++) {
                View row = original.get(i);
                if (list.getChildAt(i) == row) continue;
                list.removeView(row);
                list.addView(row, i);
            }
        }
        original.clear();
    }
}
