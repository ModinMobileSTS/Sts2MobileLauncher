package com.godot.game;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import io.github.rosemoe.sora.lang.EmptyLanguage;
import io.github.rosemoe.sora.lang.Language;
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager;
import io.github.rosemoe.sora.lang.analysis.AsyncIncrementalAnalyzeManager;
import io.github.rosemoe.sora.lang.analysis.IncrementalAnalyzeManager.LineTokenizeResult;
import io.github.rosemoe.sora.lang.styling.CodeBlock;
import io.github.rosemoe.sora.lang.styling.Span;
import io.github.rosemoe.sora.text.Content;
import io.github.rosemoe.sora.widget.SymbolPairMatch;

import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.ATTRIBUTE_NAME;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.COMMENT;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.FUNCTION_NAME;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.HTML_TAG;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.IDENTIFIER_VAR;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.KEYWORD;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.LITERAL;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.OPERATOR;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.TEXT_NORMAL;

enum EditorSyntax {
	TEXT, JSON, YAML, CONFIG, XML, CODE;

	static EditorSyntax detect(String fileName) {
		int dot = fileName.lastIndexOf('.');
		if (dot < 0) return TEXT;
		return switch (fileName.substring(dot + 1).toLowerCase(Locale.ROOT)) {
			case "json", "jsonc", "json5", "jsonl", "save" -> JSON;
			case "yaml", "yml" -> YAML;
			case "cfg", "ini", "properties", "toml", "conf", "env", "godot", "tscn", "tres" -> CONFIG;
			case "xml", "html", "htm", "xhtml", "svg", "csproj" -> XML;
			case "cs", "java", "kt", "kts", "gd", "gdshader", "js", "mjs", "cjs", "jsx", "ts", "tsx",
					"lua", "py", "sh", "bash", "zsh", "c", "h", "cpp", "hpp", "rs", "go", "rb", "gradle" -> CODE;
			default -> TEXT;
		};
	}

	String label() {
		return switch (this) {
			case TEXT -> "TXT";
			case CONFIG -> "INI";
			default -> name();
		};
	}

	Language language() {
		return new EmptyLanguage() {
			private final AnalyzeManager manager = EditorSyntax.this == TEXT
					? new EmptyAnalyzeManager() : new Analyzer(EditorSyntax.this);
			private final SymbolPairMatch pairs = new SymbolPairMatch();

			@Override public AnalyzeManager getAnalyzeManager() { return manager; }
			@Override public SymbolPairMatch getSymbolPairs() { return pairs; }
		};
	}

	// Keep only the lexical context at each line boundary, never tokens or source text.
	private record State(String closer, int color, int indent) {
		State(String closer, int color) { this(closer, color, 0); }
	}

	private static final State NORMAL = new State("", TEXT_NORMAL);
	private static final State TAG_NAME = new State("", HTML_TAG);
	private static final State ATTRIBUTES = new State("", ATTRIBUTE_NAME);
	private static final State BLOCK_COMMENT = new State("*/", COMMENT);
	private static final State LUA_COMMENT = new State("]]", COMMENT);
	private static final State XML_COMMENT = new State("-->", COMMENT);
	private static final State CDATA = new State("]]>", LITERAL);
	private static final State DOUBLE = new State("\"", LITERAL);
	private static final State SINGLE = new State("'", LITERAL);
	private static final State BACKTICK = new State("`", LITERAL);
	private static final State TRIPLE_DOUBLE = new State("\"\"\"", LITERAL);
	private static final State TRIPLE_SINGLE = new State("'''", LITERAL);

	private static final class Analyzer extends AsyncIncrementalAnalyzeManager<State, Void> {
		private final EditorSyntax mode;

		Analyzer(EditorSyntax mode) { this.mode = mode; }

		@Override public State getInitialState() { return NORMAL; }
		@Override public boolean stateEquals(State a, State b) { return a.equals(b); }

		@Override
		public LineTokenizeResult<State, Void> tokenizeLine(CharSequence line, State state, int lineIndex) {
			return new Lexer(mode, line, state).scan();
		}

		@Override
		public List<Span> generateSpansForLine(LineTokenizeResult<State, Void> result) {
			return result.spans;
		}

		@Override
		public List<CodeBlock> computeBlocks(Content text, CodeBlockAnalyzeDelegate delegate) {
			return null; // No document-wide block pass on edits.
		}
	}

	private static final class Lexer {
		// Bound both scanning and Sora's retained spans, including on minified saves.
		private static final int MAX_COLUMNS = 8192;
		private static final int MAX_SPANS = 512;
		private static final String FLOW = "[]{},";
		private static final String[] KEYWORDS = ("abstract and as async await bool boolean break byte case catch char class const continue "
				+ "def do double elif else elseif end enum export extends final finally float for from fun func function if implements "
				+ "import in int interface internal is let local long match namespace new nil None not null object or override package "
				+ "pass private protected public raise ref return self short static string struct super switch then this throw throws "
				+ "try typeof undefined using val var virtual void when while with yield").split(" ");

		private final EditorSyntax mode;
		private final CharSequence text;
		private final int end;
		private final List<Span> spans = new ArrayList<>(6);
		private State state;
		private int pos;
		private int keyIndent;
		private boolean afterKey;

		Lexer(EditorSyntax mode, CharSequence text, State state) {
			this.mode = mode;
			this.text = text;
			this.state = state;
			int limit = Math.min(text.length(), MAX_COLUMNS);
			if (limit < text.length() && Character.isHighSurrogate(text.charAt(limit - 1))) limit--;
			end = limit;
		}

		LineTokenizeResult<State, Void> scan() {
			if (mode == YAML) {
				keyIndent = spaces(0);
				if (state.indent > 0) {
					if (keyIndent >= state.indent || keyIndent == end) {
						paint(0, LITERAL);
						pos = end;
					} else state = NORMAL;
				}
			}
			while (pos < end && spans.size() < MAX_SPANS - 1) {
				int start = pos;
				int color;
				if (!state.closer.isEmpty()) color = delimited(state, 0);
				else if (blank(at(pos))) {
					pos = spaces(pos);
					continue;
				} else color = token(at(pos));
				if (color == ATTRIBUTE_NAME) keyIndent = start;
				paint(start, color);
			}
			if (pos < text.length()) {
				// A closing delimiter may lie in the unscanned tail. Resume cleanly next line.
				paint(pos, TEXT_NORMAL);
				state = NORMAL;
			}
			if (spans.isEmpty()) paint(0, TEXT_NORMAL);
			return new LineTokenizeResult<>(state, null, spans);
		}

		private void paint(int start, int color) {
			if (spans.isEmpty() && start > 0) spans.add(Span.obtain(0, TEXT_NORMAL));
			if (spans.isEmpty() || spans.get(spans.size() - 1).getStyle() != color) {
				spans.add(Span.obtain(start, color));
			}
		}

		private int token(char c) {
			if (mode == XML && state == NORMAL) {
				if (starts(pos, "<!--")) return delimited(XML_COMMENT, 4);
				if (starts(pos, "<![CDATA[")) return delimited(CDATA, 9);
				if (c != '<') {
					while (pos < end && at(pos) != '<') pos++;
					return TEXT_NORMAL;
				}
				pos++;
				if ("/!?".indexOf(at(pos)) >= 0) pos++;
				state = TAG_NAME;
				return OPERATOR;
			}
			if (c == '"' || c == '\'') {
				if ((mode == CODE || mode == CONFIG) && at(pos + 1) == c && at(pos + 2) == c) {
					return delimited(c == '"' ? TRIPLE_DOUBLE : TRIPLE_SINGLE, 3);
				}
				return delimited(c == '"' ? DOUBLE : SINGLE, 1);
			}
			if (mode == XML) {
				if ("=/>?".indexOf(c) >= 0) {
					if (c == '>') state = NORMAL;
					pos++;
					return OPERATOR;
				}
				int color = state.color;
				state = ATTRIBUTES;
				while (pos < end && !blank(at(pos)) && "=/>?\"'".indexOf(at(pos)) < 0) pos++;
				return color;
			}
			if (mode == YAML || mode == CONFIG) return data(c);
			if (mode == CODE && c == '`') return delimited(BACKTICK, 1);
			if (starts(pos, "/*")) return delimited(BLOCK_COMMENT, 2);
			if (mode == CODE && starts(pos, "--[[")) return delimited(LUA_COMMENT, 4);
			if (starts(pos, "//") || mode == CODE && (c == '#' || starts(pos, "--") && (pos == 0 || blank(at(pos - 1))))) {
				pos = end;
				return COMMENT;
			}
			int start = pos;
			pos = numberEnd(start);
			if (pos > start) return IDENTIFIER_VAR;
			pos++;
			if (!Character.isJavaIdentifierStart(c)) return OPERATOR;
			while (pos < end && Character.isJavaIdentifierPart(at(pos))) pos++;
			if (mode == JSON && at(spaces(pos)) == ':') return ATTRIBUTE_NAME;
			if (keyword(start, pos)) return KEYWORD;
			if (mode == CODE && at(spaces(pos)) == '(') return FUNCTION_NAME;
			return TEXT_NORMAL;
		}

		private int delimited(State block, int opening) {
			pos += opening;
			boolean quote = block.color == LITERAL && block != CDATA;
			boolean doubled = mode == YAML && block == SINGLE;
			while (pos < end) {
				if (quote && !doubled && mode != XML && at(pos) == '\\') {
					pos = Math.min(pos + 2, end);
				} else if (starts(pos, block.closer)) {
					pos += block.closer.length();
					if (doubled && at(pos) == '\'') {
						pos++;
						continue;
					}
					state = quote && mode == XML ? ATTRIBUTES : NORMAL;
					if (quote && mode != XML && mode != CODE) {
						char next = at(spaces(pos));
						if (next == ':' || mode == CONFIG && next == '=') return ATTRIBUTE_NAME;
					}
					return block.color;
				} else pos++;
			}
			// An unfinished ordinary JSON or code string must not recolor the rest of the file.
			state = (block == SINGLE || block == DOUBLE) && mode != YAML && mode != XML ? NORMAL : block;
			return block.color;
		}

		private int data(char c) {
			if (c == '#' || mode == CONFIG && (c == ';' || c == '!' && spans.isEmpty())) {
				pos = end;
				return COMMENT;
			}
			if (mode == CONFIG && c == '[' && spans.isEmpty()) {
				while (pos < end && at(pos) != ']') pos++;
				while (at(pos) == ']') pos++;
				return HTML_TAG;
			}
			if (mode == YAML && (c == '|' || c == '>')) {
				pos++;
				int indent = 1;
				while (at(pos) == '+' || at(pos) == '-' || digit(at(pos))) {
					if (digit(at(pos))) indent = at(pos) - '0';
					pos++;
				}
				state = new State("", LITERAL, keyIndent + indent);
				return OPERATOR;
			}
			if (FLOW.indexOf(c) >= 0 || c == ':' || mode == CONFIG && c == '=' || mode == YAML && c == '-' && blank(at(pos + 1))) {
				pos++;
				afterKey = c == ':' || c == '=';
				return OPERATOR;
			}
			int start = pos++;
			while (pos < end) {
				char ch = at(pos);
				if (FLOW.indexOf(ch) >= 0) break;
				if ((ch == '#' || mode == CONFIG && ch == ';') && blank(at(pos - 1))) break;
				if (!afterKey && (mode == CONFIG ? ch == '=' || ch == ':' : ch == ':' &&
						(pos + 1 == end || blank(at(pos + 1)) || FLOW.indexOf(at(pos + 1)) >= 0))) return ATTRIBUTE_NAME;
				pos++;
			}
			int stop = pos;
			while (blank(at(stop - 1))) stop--;
			if (keyword(start, stop) || c == '~' && stop == start + 1) return KEYWORD;
			return numberEnd(start) == stop ? IDENTIFIER_VAR : LITERAL;
		}

		private boolean keyword(int start, int stop) {
			if (word(start, stop, "true") || word(start, stop, "false") || word(start, stop, "null")) return true;
			if (mode == YAML || mode == CONFIG) {
				return word(start, stop, "yes") || word(start, stop, "no") || word(start, stop, "on") || word(start, stop, "off");
			}
			if (mode == CODE) {
				for (String word : KEYWORDS) {
					if (word.length() == stop - start && word.charAt(0) == at(start) && starts(start, word)) return true;
				}
			}
			return false;
		}

		private boolean word(int start, int stop, String lower) {
			if (stop - start != lower.length()) return false;
			for (int i = 0; i < lower.length(); i++) {
				if (Character.toLowerCase(at(start + i)) != lower.charAt(i)) return false;
			}
			return true;
		}

		private int numberEnd(int start) {
			int i = start;
			if (at(i) == '-' || at(i) == '+') i++;
			if (at(i) == '0' && (at(i + 1) == 'x' || at(i + 1) == 'X') && Character.digit(at(i + 2), 16) >= 0) {
				i += 3;
				while (Character.digit(at(i), 16) >= 0) i++;
				return i;
			}
			if (!digit(at(i)) && !(at(i) == '.' && digit(at(i + 1)))) return start;
			while (digit(at(i))) i++;
			if (at(i) == '.') {
				i++;
				while (digit(at(i))) i++;
			}
			if (at(i) == 'e' || at(i) == 'E') {
				int exponent = i + 1;
				if (at(exponent) == '+' || at(exponent) == '-') exponent++;
				if (digit(at(exponent))) {
					i = exponent + 1;
					while (digit(at(i))) i++;
				}
			}
			return i;
		}

		private boolean starts(int start, String token) {
			if (start + token.length() > end) return false;
			for (int i = 0; i < token.length(); i++) {
				if (at(start + i) != token.charAt(i)) return false;
			}
			return true;
		}

		private int spaces(int i) {
			while (blank(at(i))) i++;
			return i;
		}

		private char at(int i) { return i < end ? text.charAt(i) : 0; }
		private static boolean digit(char c) { return c >= '0' && c <= '9'; }
		private static boolean blank(char c) { return c == ' ' || c == '\t'; }
	}
}
