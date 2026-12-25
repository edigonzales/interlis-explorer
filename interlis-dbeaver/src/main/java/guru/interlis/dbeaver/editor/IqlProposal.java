package guru.interlis.dbeaver.editor;

import guru.interlis.dbeaver.datasource.InterlisDataSource;
import guru.interlis.explorer.Iql;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.IDocumentExtension4;
import org.eclipse.jface.text.contentassist.CompletionProposal;
import org.eclipse.jface.text.contentassist.ICompletionProposal;
import org.eclipse.jface.text.contentassist.IContextInformation;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.graphics.Point;

import java.util.List;
import java.util.function.Supplier;

final class IqlProposal implements ICompletionProposal {
    record Context(IDocument document, long revision, int caret, InterlisDataSource session, long binding) {
        Context(IDocument document, int caret, InterlisDataSource session, long binding) {
            this(document, ((IDocumentExtension4) document).getModificationStamp(), caret, session, binding);
        }
    }

    private final Context context;
    private final Supplier<Context> current;
    private final Runnable onApplied;
    private final CompletionProposal proposal;
    private boolean applied;

    private IqlProposal(Iql.Completion completion, Context context, Supplier<Context> current, Runnable onApplied) {
        this.context = context;
        this.current = current;
        this.onApplied = onApplied;
        proposal = new CompletionProposal(completion.text(), completion.start(), completion.end() - completion.start(),
                completion.text().length(), null, completion.text(), null, completion.description());
    }

    static List<IqlProposal> compute(Context context, Supplier<Context> current, Runnable onApplied) {
        if (context == null) return List.of();
        var plan = context.session() == null ? null : context.session().activePlan();
        String text = context.document().get();
        var proposals = plan == null ? Iql.complete(text, context.caret()) : Iql.complete(plan, text, context.caret());
        if (!context.equals(current.get())) return List.of();
        return proposals.stream().map(completion -> new IqlProposal(completion, context, current, onApplied)).toList();
    }

    @Override
    public void apply(IDocument document) {
        applied = document == context.document() && context.equals(current.get());
        if (applied) {
            proposal.apply(document);
            onApplied.run();
        }
    }

    @Override public Point getSelection(IDocument document) { return applied ? proposal.getSelection(document) : null; }
    @Override public String getAdditionalProposalInfo() { return proposal.getAdditionalProposalInfo(); }
    @Override public String getDisplayString() { return proposal.getDisplayString(); }
    @Override public Image getImage() { return proposal.getImage(); }
    @Override public IContextInformation getContextInformation() { return proposal.getContextInformation(); }
}
