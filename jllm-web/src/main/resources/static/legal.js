// The legal pages render through the shared safe markdown renderer (see markdown.js): headings start at h2 (# -> h2),
// single newlines join into one paragraph, and there is no code copy button.
import {renderMarkdown as render} from './markdown.js';

export const renderMarkdown = md => render(md, {breaks: false, headingOffset: 1, copyButton: false});
