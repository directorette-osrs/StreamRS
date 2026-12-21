package io.streamrs;

import java.awt.Component;
import java.awt.Dimension;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.Timer;
import net.runelite.client.ui.PluginPanel;

final class StreamRsPanel extends PluginPanel
{
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MMM d, uuuu, h:mm a z")
        .withZone(ZoneId.systemDefault());
    private final StreamSession session;
    private final JTextField url = new JTextField(12);
    private final JTextArea status = plainText();
    private final JButton review = new JButton("Review sharing");
    private final Map<String, JButton> categoryButtons = new LinkedHashMap<>();
    private final JButton stop = new JButton("Stop sharing");
    private final Timer timer;

    StreamRsPanel(StreamSession session)
    {
        this.session = session;
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        JLabel label = new JLabel("Event config URL");
        label.setLabelFor(url);
        addRow(label);
        url.setText(session.view().configUrl);
        url.setMaximumSize(new Dimension(Integer.MAX_VALUE, url.getPreferredSize().height));
        addRow(url);
        JButton load = new JButton("Load event");
        load.addActionListener(event -> load());
        url.addActionListener(event -> load());
        addRow(load);
        JButton refresh = new JButton("Refresh config");
        refresh.addActionListener(event -> session.refresh());
        addRow(refresh);
        addRow(status);
        review.addActionListener(event -> reviewSharing());
        addRow(review);
        for (String category : ObservationType.categories(true))
        {
            JButton button = new JButton();
            button.addActionListener(event ->
            {
                StreamSession.View view = session.view();
                if (view.approval != null)
                {
                    session.setPermission(view, category, !view.approval.allows(category));
                }
                render();
            });
            categoryButtons.put(category, button);
            add(button);
        }
        stop.addActionListener(event ->
        {
            session.stopSharing(session.view());
            render();
        });
        addRow(stop);
        timer = new Timer(400, event -> render());
        timer.start();
        render();
    }

    private void addRow(javax.swing.JComponent component)
    {
        component.setAlignmentX(Component.LEFT_ALIGNMENT);
        add(component);
        add(Box.createVerticalStrut(6));
    }

    private void load()
    {
        session.setEventUrl(url.getText());
        render();
    }

    private void render()
    {
        StreamSession.View view = session.view();
        String sharing = "Sharing off";
        if (view.approval != null)
        {
            sharing = view.reapprove ? "Sharing paused. Review sharing to resume."
                : "Approval ends " + DATE.format(view.approval.expires) + ".";
        }
        String configStatus = view.status.isEmpty() && view.active != null ? "Event config loaded." : view.status;
        String details = sharing + view.connection + (view.name == null ? "\nLog in to approve an event." : "\nAccount " + view.name)
            + (view.offered != null && view.offered.requests(ObservationType.ACTIVITY_LOOT)
                ? session.isLootTrackerActive() ? "\nLoot Tracker active" : "\nLoot Tracker off. Activity loot unavailable." : "")
            + (configStatus.isEmpty() ? "" : "\n" + configStatus)
            + (view.configFailures == 0 ? "" : "\nConfig failures " + view.configFailures)
            + (view.admitted == 0 ? "" : "\nObservations admitted " + view.admitted)
            + (view.dropped == 0 ? "" : "\nObservations dropped " + view.dropped)
            + (view.aggregateSummariesDropped == 0 ? "" : "\nAggregate summaries dropped " + view.aggregateSummariesDropped)
            + (view.gapsReported == 0 ? "" : "\nGap reports acknowledged " + view.gapsReported)
            + (view.screenshotsOmitted == 0 ? "" : "\nScreenshots omitted " + view.screenshotsOmitted)
            + (view.approval == null ? "" : "\nQueued messages " + view.queueDepth)
            + (view.queueDepth == 0 ? "" : " (oldest " + view.oldestSeconds + "s)")
            + (view.submissionAttempts == 0 ? "" : "\nSubmission attempts " + view.submissionAttempts
                + "\nAttempted body bytes " + view.submittedBytes)
            + (view.retryMillis == 0 ? "" : "\nRetry in " + (view.retryMillis + 999) / 1000 + "s")
            + (view.lastAcknowledgment == null ? "" : "\nLast acknowledgment " + DATE.format(view.lastAcknowledgment));
        if (!status.getText().equals(details))
        {
            status.setText(details);
        }
        review.setEnabled(view.offered != null && view.account != null);
        review.setText(view.approval != null && !view.pending && !view.reapprove ? "Review or extend sharing" : "Review sharing");
        for (var entry : categoryButtons.entrySet())
        {
            String category = entry.getKey();
            JButton button = entry.getValue();
            boolean visible = view.approval != null && view.approval.permissions.containsKey(category);
            button.setVisible(visible);
            button.setEnabled(visible && !view.reapprove);
            if (visible)
            {
                button.setText((view.approval.allows(category) ? "Block " : "Allow ") + categoryLabel(category));
                button.setToolTipText(view.approval.containerScope.contains(category)
                    ? "Includes full slot, item ID, and quantity snapshots for eligible matches." : null);
            }
        }
        stop.setEnabled(view.approval != null);
    }

    private void reviewSharing()
    {
        StreamSession.View view = session.view();
        if (view.offered == null || view.account == null)
        {
            return;
        }
        JPanel form = new JPanel();
        form.setLayout(new BoxLayout(form, BoxLayout.Y_AXIS));
        JTextArea offer = plainText();
        offer.setColumns(38);
        offer.setRows(12);
        StringBuilder description = new StringBuilder("Share with " + view.offered.uploadUrl.toASCIIString() + "\n\nEvent "
            + view.offered.eventId + "\nRuneScape account " + view.name + "\n\n");
        if (view.offered.catalogVersion == 2 && view.offered.categories.contains("game_messages"))
        {
            description.append("Rules can match any game or spam message. Match IDs, timing and numeric captures "
                + "may reveal message content. Message text is never sent as a field.\n\n");
        }
        if (view.offered.categories.contains(ObservationType.ACTIVITY_LOOT.category))
        {
            description.append("Activity loot shares reward sources and item stacks. When requested and allowed, "
                + "check-ins also report whether Loot Tracker is active.\n\n");
        }
        for (String category : view.offered.categories)
        {
            description.append(categoryLabel(category))
                .append(view.offered.requestsCategory(category) ? " (active)\n" : " (available)\n");
        }
        description.append("\nThe server can change what rules report within allowed categories. A rule may report "
            + "individual matches or summarize matches over time. The server receives your initial permissions, "
            + "permission changes, and outcomes of replacement configs it sends. Periodic check-ins send the plugin "
            + "version and active config ID.\n\nQueued messages and attachments are stored on this device and may be "
            + "sent after RuneLite restarts while this account's approval is still valid.");
        if (!view.offered.containerEvidence.isEmpty())
        {
            description.append("\n\nFull snapshots can include every occupied slot, item ID, and quantity in: ")
                .append(String.join(", ", new java.util.TreeSet<>(view.offered.containerEvidence))).append(".");
        }
        if (view.offered.categories.contains(ObservationType.SCREENSHOTS))
        {
            description.append("\n\nScreenshots may include visible chat and player names. Choose Chat in screenshots "
                + "in the StreamRS plugin settings.");
        }
        offer.setText(description.toString());
        offer.setCaretPosition(0);
        form.add(new JScrollPane(offer));
        Map<String, JCheckBox> choices = new LinkedHashMap<>();
        for (String category : view.offered.categories)
        {
            boolean previouslyOffered = view.approval != null && view.active.catalogVersion == view.offered.catalogVersion && view.approval.permissions.containsKey(category);
            boolean allow = previouslyOffered ? view.approval.allows(category) : view.offered.catalogVersion == 1 && category.equals("game_messages");
            JCheckBox choice = new JCheckBox("Allow " + categoryLabel(category), allow);
            choices.put(category, choice);
            form.add(choice);
        }
        JSpinner days = new JSpinner(new SpinnerNumberModel(7, 1, 30, 1));
        JPanel duration = new JPanel();
        duration.add(new JLabel("Days of approval"));
        duration.add(days);
        form.add(duration);
        JLabel ends = new JLabel();
        form.add(ends);
        Object[] options = {"Allow until shown time", "View exact fields and limits", "Cancel"};
        for (;;)
        {
            Instant displayedExpiry = Instant.now();
            Instant[] chosen = {displayedExpiry.plus(((Number) days.getValue()).intValue(), ChronoUnit.DAYS)};
            javax.swing.event.ChangeListener update = event ->
            {
                chosen[0] = displayedExpiry.plus(((Number) days.getValue()).intValue(), ChronoUnit.DAYS);
                ends.setText("Ends " + DATE.format(chosen[0]));
            };
            update.stateChanged(null);
            days.addChangeListener(update);
            int choice = JOptionPane.showOptionDialog(this, form, "Share gameplay data with this server?",
                JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, options, options[2]);
            days.removeChangeListener(update);
            if (choice == 0)
            {
                Map<String, Boolean> permissions = new LinkedHashMap<>();
                choices.forEach((category, checkbox) -> permissions.put(category, checkbox.isSelected()));
                session.approve(view, chosen[0], permissions);
                break;
            }
            if (choice != 1)
            {
                break;
            }
            StringBuilder fields = new StringBuilder();
            for (ObservationType type : ObservationType.values())
            {
                if (view.offered.categories.contains(type.category))
                {
                    fields.append(type.key).append(" may send ").append(String.join(", ", type.maxFields.keySet()))
                        .append(".\n");
                }
            }
            if (view.offered.categories.contains(ObservationType.SCREENSHOTS))
            {
                fields.append("Screenshots may share the game frame, up to 2 per minute and 20 per hour. "
                    + "Each image can use up to 4 MiB minus 16 KiB for submission metadata.\n");
            }
            JOptionPane.showMessageDialog(this, fields + "\nIndividual observations include rule IDs, session IDs, "
                + "and timestamps. Summaries can report match counts, numeric totals or maxima, or up to 64 distinct "
                + "values from one field in a 1- to 60-minute window. They include the rule ID and window times. "
                + "The receiver gets an event-scoped random participant ID.\n"
                + "Limits are 180 observations and 60 submissions per rolling minute, "
                + "4 MiB per submission, and 16 MiB per rolling hour.\n"
                + "StreamRS filters message text locally.", "Observation fields and limits", JOptionPane.PLAIN_MESSAGE);
        }
        render();
    }

    private static String categoryLabel(String category)
    {
        switch (category)
        {
            case "game_messages": return "game messages";
            case "loot": return "NPC loot";
            case "activity_loot": return "activity loot";
            case "combat": return "local NPC combat";
            case "xp": return "skill XP";
            case "location": return "region changes";
            case "varbits": return "varbit changes";
            case "varplayers": return "VarPlayer changes";
            case "equipment": return "equipment changes";
            case "inventory": return "backpack changes";
            case ObservationType.SCREENSHOTS: return "screenshots";
            default: throw new IllegalArgumentException("Unsupported category");
        }
    }

    void close()
    {
        timer.stop();
    }

    private static JTextArea plainText()
    {
        JTextArea text = new JTextArea(0, 16);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.setEditable(false);
        text.setOpaque(false);
        return text;
    }
}
