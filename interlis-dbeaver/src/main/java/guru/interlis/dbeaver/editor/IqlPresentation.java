package guru.interlis.dbeaver.editor;

import guru.interlis.explorer.Iql;
import org.eclipse.jface.text.DocumentEvent;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.IRegion;
import org.eclipse.jface.text.ITypedRegion;
import org.eclipse.jface.text.Region;
import org.eclipse.jface.text.TextPresentation;
import org.eclipse.jface.text.presentation.IPresentationDamager;
import org.eclipse.jface.text.presentation.IPresentationRepairer;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyleRange;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.graphics.Color;
import org.eclipse.swt.graphics.RGB;

import java.util.function.BooleanSupplier;

final class IqlPresentation implements IPresentationDamager, IPresentationRepairer {
    private final StyledText widget;
    private final BooleanSupplier boldKeywords;
    private IDocument document;

    IqlPresentation(StyledText widget, BooleanSupplier boldKeywords) {
        this.widget = widget;
        this.boldKeywords = boldKeywords;
    }

    @Override public void setDocument(IDocument document) { this.document = document; }

    @Override
    public IRegion getDamageRegion(ITypedRegion partition, DocumentEvent event, boolean partitioningChanged) {
        // Changing a quote or a block comment can recolor later lines.
        return new Region(0, document.getLength());
    }

    @Override
    public void createPresentation(TextPresentation presentation, ITypedRegion damage) {
        presentation.setDefaultStyleRange(new StyleRange(damage.getOffset(), damage.getLength(), null, null));
        var background = widget.getBackground().getRGB();
        boolean dark = 299 * background.red + 587 * background.green + 114 * background.blue < 128_000;
        var colors = new Color[]{
                new Color(dark ? new RGB(139, 188, 255) : new RGB(0, 70, 145)),
                new Color(dark ? new RGB(218, 171, 255) : new RGB(107, 38, 138)),
                new Color(dark ? new RGB(156, 217, 161) : new RGB(29, 111, 46))
        };
        boolean bold = boldKeywords.getAsBoolean();
        int end = damage.getOffset() + damage.getLength();
        for (var highlight : Iql.highlights(document.get())) {
            int start = Math.max(damage.getOffset(), highlight.start());
            int length = Math.min(end, highlight.end()) - start;
            if (length > 0) {
                int style = bold && highlight.kind() == Iql.HighlightKind.KEYWORD ? SWT.BOLD : SWT.NORMAL;
                presentation.addStyleRange(new StyleRange(start, length, colors[highlight.kind().ordinal()], null, style));
            }
        }
    }
}
