package com.bytedance.tools.codelocator.utils;

import android.app.Application;
import android.graphics.Rect;
import android.os.Looper;
import android.util.Log;
import android.view.View;

import com.bytedance.tools.codelocator.CodeLocator;
import com.bytedance.tools.codelocator.model.WView;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public final class ComposeViewUtils {

    private static final String COMPOSE_VIEW = "androidx.compose.ui.platform.AndroidComposeView";
    private static final String TOOLING = "androidx.compose.ui.tooling.data.SlotTreeKt";
    private static final String COMPOSITION_DATA = "androidx.compose.runtime.tooling.CompositionData";
    private static final int MAX_DEPTH = 128;
    private static final int MAX_NODES = 5000;

    private ComposeViewUtils() {
    }

    public static void enableSourceInformation(Application application) {
        if (!ActivityUtils.isApkInDebug(application)) {
            return;
        }
        try {
            ClassLoader loader = application.getClassLoader();
            Class.forName(TOOLING, false, loader);
            Class.forName("androidx.compose.ui.platform.InspectableValueKt", true, loader)
                    .getMethod("setDebugInspectorInfoEnabled", boolean.class).invoke(null, true);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            // Compose and its tooling are optional dependencies.
        }
    }

    static List<WView> capture(View host) {
        if (!COMPOSE_VIEW.equals(host.getClass().getName()) || !host.isAttachedToWindow()
                || Looper.myLooper() != Looper.getMainLooper() || !ActivityUtils.isApkInDebug(host.getContext())) {
            return Collections.emptyList();
        }

        List<WView> nodes = new ArrayList<>();
        Capture capture = new Capture(host);
        try {
            capture.readComposition(nodes);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError error) {
            nodes.clear();
            Log.d(CodeLocator.TAG, "Compose source information unavailable", error);
        }
        if (nodes.isEmpty()) {
            try {
                capture.readSemantics(nodes);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                Log.d(CodeLocator.TAG, "Compose semantics unavailable", error);
            }
        }
        return nodes;
    }

    private static final class Capture {
        private final View host;
        private final ClassLoader loader;
        private final int[] hostInWindow = new int[2];
        private int visited;

        Capture(View host) {
            this.host = host;
            loader = host.getClass().getClassLoader();
            host.getLocationInWindow(hostInWindow);
        }

        void readComposition(List<WView> output) throws ReflectiveOperationException {
            int tagId = host.getResources().getIdentifier(
                    "inspection_slot_table_set", "id", host.getContext().getPackageName());
            if (tagId == 0) {
                tagId = Class.forName("androidx.compose.ui.R$id", false, loader)
                        .getField("inspection_slot_table_set").getInt(null);
            }
            Object tables = host.getTag(tagId);
            if (tables == null && host.getParent() instanceof View) {
                tables = ((View) host.getParent()).getTag(tagId);
            }
            if (!(tables instanceof Iterable)) {
                return;
            }
            Class<?> dataType = Class.forName(COMPOSITION_DATA, false, loader);
            Method asTree = Class.forName(TOOLING, true, loader).getMethod("asTree", dataType);
            for (Object table : (Iterable<?>) tables) {
                if (dataType.isInstance(table) && visited < MAX_NODES) {
                    appendGroup(asTree.invoke(null, table), output, hostInWindow[0], hostInWindow[1], 0);
                }
            }
        }

        private void appendGroup(Object group, List<WView> output, int parentX,
                                 int parentY, int depth) throws ReflectiveOperationException {
            if (group == null || depth == MAX_DEPTH || visited++ >= MAX_NODES) {
                return;
            }
            String name = (String) call(group, "getName");
            Rect bounds = readBounds(call(group, "getBox"));
            if (name != null && !name.isEmpty() && !bounds.isEmpty()) {
                WView node = composeNode(name, bounds, parentX, parentY);
                Object source = call(group, "getLocation");
                if (source != null) {
                    String file = (String) call(source, "getSourceFile");
                    int offset = (int) call(source, "getOffset");
                    int line = (int) call(source, "getLineNumber");
                    if (file != null && file.endsWith(".kt") && (offset >= 0 || line >= 0)) {
                        node.setComposeSource(new WView.ComposeSource(
                                file, (int) call(source, "getPackageHash"), offset, line));
                    }
                }
                output.add(node);
                List<WView> children = new ArrayList<>();
                appendGroups(group, children, bounds.left, bounds.top, depth + 1);
                if (!children.isEmpty()) {
                    node.setChildren(children);
                }
            } else {
                appendGroups(group, output, parentX, parentY, depth + 1);
            }
        }

        private void appendGroups(Object group, List<WView> output, int parentX,
                                  int parentY, int depth) throws ReflectiveOperationException {
            for (Object child : (Iterable<?>) call(group, "getChildren")) {
                if (visited >= MAX_NODES) {
                    break;
                }
                appendGroup(child, output, parentX, parentY, depth);
            }
        }

        void readSemantics(List<WView> output) throws ReflectiveOperationException {
            visited = 0;
            Object owner = call(host, "getSemanticsOwner");
            Object root = call(owner, "getUnmergedRootSemanticsNode");
            for (Object child : (Iterable<?>) call(root, "getChildren")) {
                appendSemantics(child, output, 0, 0, 0);
            }
        }

        private void appendSemantics(Object semantics, List<WView> output, int parentX,
                                     int parentY, int depth) throws ReflectiveOperationException {
            if (depth == MAX_DEPTH || visited++ >= MAX_NODES) {
                return;
            }
            Rect bounds = readBounds(call(semantics, "getBoundsInRoot"));
            if (bounds.isEmpty()) {
                for (Object child : (Iterable<?>) call(semantics, "getChildren")) {
                    appendSemantics(child, output, parentX, parentY, depth + 1);
                }
                return;
            }

            String name = "Compose";
            String text = null;
            for (Object property : (Iterable<?>) call(semantics, "getConfig")) {
                Map.Entry<?, ?> entry = (Map.Entry<?, ?>) property;
                String key = (String) call(entry.getKey(), "getName");
                if ("Role".equals(key)) {
                    name = "Compose " + entry.getValue();
                } else if ("Text".equals(key) || "EditableText".equals(key)) {
                    text = semanticsText(entry.getValue());
                } else if ("ContentDescription".equals(key) && text == null) {
                    text = semanticsText(entry.getValue());
                }
            }
            WView node = composeNode(name, bounds, parentX, parentY);
            node.setMemAddr("compose:" + Integer.toHexString(System.identityHashCode(host))
                    + ":semantics:" + call(semantics, "getId"));
            if (text != null && !text.isEmpty()) {
                node.setType(WView.Type.TYPE_TEXT);
                node.setText(text);
            }
            output.add(node);
            List<WView> children = new ArrayList<>();
            for (Object child : (Iterable<?>) call(semantics, "getChildren")) {
                appendSemantics(child, children, bounds.left, bounds.top, depth + 1);
            }
            if (!children.isEmpty()) {
                node.setChildren(children);
            }
        }

        private WView composeNode(String name, Rect bounds, int parentX, int parentY) {
            WView node = new WView();
            node.setComposeNode(true);
            node.setId(WView.NO_ID);
            node.setClassName(name);
            node.setMemAddr("compose:" + Integer.toHexString(System.identityHashCode(host)) + ":" + visited);
            node.setLeft(bounds.left - parentX);
            node.setTop(bounds.top - parentY);
            node.setRight(bounds.right - parentX);
            node.setBottom(bounds.bottom - parentY);
            node.setLayoutWidth(bounds.width());
            node.setLayoutHeight(bounds.height());
            node.setVisibility('V');
            node.setEnabled(true);
            node.setAlpha(1);
            node.setScaleX(1);
            node.setScaleY(1);
            return node;
        }
    }

    private static String semanticsText(Object value) {
        if (!(value instanceof List)) {
            return value == null ? null : value.toString();
        }
        StringBuilder text = new StringBuilder();
        for (Object part : (List<?>) value) {
            if (text.length() > 0) {
                text.append(' ');
            }
            text.append(part);
        }
        return text.toString();
    }

    private static Rect readBounds(Object rect) throws ReflectiveOperationException {
        return new Rect(
                Math.round(((Number) call(rect, "getLeft")).floatValue()),
                Math.round(((Number) call(rect, "getTop")).floatValue()),
                Math.round(((Number) call(rect, "getRight")).floatValue()),
                Math.round(((Number) call(rect, "getBottom")).floatValue()));
    }

    private static Object call(Object receiver, String method) throws ReflectiveOperationException {
        return receiver.getClass().getMethod(method).invoke(receiver);
    }
}
