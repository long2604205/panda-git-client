package org.jetbrains.plugins.textmate.language.syntax.highlighting;

import com.intellij.openapi.diff.DiffColors;
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors;
import com.intellij.openapi.editor.HighlighterColors;
import com.intellij.openapi.editor.colors.CodeInsightColors;
import com.intellij.openapi.editor.colors.TextAttributesKey;
import com.intellij.openapi.editor.markup.EffectType;
import com.intellij.openapi.editor.markup.TextAttributes;

import java.awt.Font;
import java.util.Map;
import java.util.Set;

public final class TextMateDefaultColorsProvider {
  private final TextAttributesKey BOLD = TextAttributesKey.createTextAttributesKey(
    "markup.bold",
    new TextAttributes(null, null, null, null, Font.BOLD));
  private final TextAttributesKey ITALIC = TextAttributesKey.createTextAttributesKey(
    "markup.italic",
    new TextAttributes(null, null, null, null, Font.ITALIC));
  private final TextAttributesKey UNDERLINE = TextAttributesKey.createTextAttributesKey(
    "markup.underline",
    new TextAttributes(null, null, null, EffectType.LINE_UNDERSCORE, Font.PLAIN));
  private final TextAttributesKey HEADING = TextAttributesKey.createTextAttributesKey(
    "markup.heading",
    new TextAttributes(null, null, null, EffectType.BOLD_LINE_UNDERSCORE, Font.PLAIN));

  private final Map<CharSequence, TextAttributesKey> DEFAULT_HIGHLIGHTING_RULES = Map.ofEntries(
    Map.entry("markup.bold", BOLD),
    Map.entry("markup.italic", ITALIC),
    Map.entry("markup.underline", UNDERLINE),
    Map.entry("markup.heading", HEADING),
    Map.entry("markup.changed", DiffColors.DIFF_MODIFIED),
    Map.entry("markup.inserted", DiffColors.DIFF_INSERTED),
    Map.entry("markup.deleted", DiffColors.DIFF_DELETED),
    Map.entry("comment", DefaultLanguageHighlighterColors.LINE_COMMENT),
    Map.entry("comment.line", DefaultLanguageHighlighterColors.LINE_COMMENT),
    Map.entry("comment.block", DefaultLanguageHighlighterColors.BLOCK_COMMENT),
    Map.entry("comment.documentation", DefaultLanguageHighlighterColors.DOC_COMMENT),
    Map.entry("constant", DefaultLanguageHighlighterColors.CONSTANT),
    Map.entry("constant.number", DefaultLanguageHighlighterColors.NUMBER),
    Map.entry("constant.numeric", DefaultLanguageHighlighterColors.NUMBER),
    Map.entry("constant.character.escape", DefaultLanguageHighlighterColors.VALID_STRING_ESCAPE),
    Map.entry("constant.character.entity", DefaultLanguageHighlighterColors.MARKUP_ENTITY),
    Map.entry("invalid", HighlighterColors.BAD_CHARACTER),
    Map.entry("invalid.deprecated", CodeInsightColors.DEPRECATED_ATTRIBUTES),
    Map.entry("keyword", DefaultLanguageHighlighterColors.KEYWORD),
    Map.entry("keyword.operator", DefaultLanguageHighlighterColors.OPERATION_SIGN),
    Map.entry("storage", DefaultLanguageHighlighterColors.KEYWORD),
    Map.entry("storage.type", DefaultLanguageHighlighterColors.KEYWORD),
    Map.entry("string", DefaultLanguageHighlighterColors.STRING),
    Map.entry("variable", DefaultLanguageHighlighterColors.LOCAL_VARIABLE),
    Map.entry("variable.parameter", DefaultLanguageHighlighterColors.PARAMETER),
    Map.entry("entity", DefaultLanguageHighlighterColors.IDENTIFIER),
    Map.entry("entity.name", DefaultLanguageHighlighterColors.CLASS_NAME),
    Map.entry("entity.name.class", DefaultLanguageHighlighterColors.CLASS_NAME),
    Map.entry("entity.name.function", DefaultLanguageHighlighterColors.FUNCTION_DECLARATION),
    Map.entry("entity.other.attribute-name", DefaultLanguageHighlighterColors.MARKUP_ATTRIBUTE),
    Map.entry("punctuation", DefaultLanguageHighlighterColors.DOT),
    Map.entry("punctuation.definition.tag", DefaultLanguageHighlighterColors.MARKUP_TAG),
    Map.entry("support.function", DefaultLanguageHighlighterColors.FUNCTION_CALL),
    Map.entry("support.type", DefaultLanguageHighlighterColors.PREDEFINED_SYMBOL),
    Map.entry("meta.tag", DefaultLanguageHighlighterColors.METADATA),
    // CSS and the style blocks of a Vue or an HTML file use scopes that no other language shares. Without a rule here
    // they fall through to `HighlighterColors.TEXT`, which paints them with the plain text colour: a stylesheet then
    // reads as one colour with a few coloured spots.
    Map.entry("support.type.property-name", DefaultLanguageHighlighterColors.INSTANCE_FIELD),
    Map.entry("meta.property-name", DefaultLanguageHighlighterColors.INSTANCE_FIELD),
    Map.entry("support.constant.property-value", DefaultLanguageHighlighterColors.CONSTANT),
    Map.entry("keyword.other.unit", DefaultLanguageHighlighterColors.NUMBER),
    Map.entry("constant.other.color", DefaultLanguageHighlighterColors.CONSTANT),
    Map.entry("constant.other.rgb-value", DefaultLanguageHighlighterColors.NUMBER),
    Map.entry("constant.other.hsl-value", DefaultLanguageHighlighterColors.NUMBER),
    Map.entry("constant.other.angle", DefaultLanguageHighlighterColors.NUMBER),
    Map.entry("constant.other.time", DefaultLanguageHighlighterColors.NUMBER),
    Map.entry("constant.other.frequency", DefaultLanguageHighlighterColors.NUMBER),
    Map.entry("constant.other.resolution", DefaultLanguageHighlighterColors.NUMBER),
    // Selectors: an element selector, a class, an id and a pseudo-class each read as a different kind of name.
    Map.entry("entity.name.tag", DefaultLanguageHighlighterColors.MARKUP_TAG),
    Map.entry("entity.other.attribute-name.class", DefaultLanguageHighlighterColors.MARKUP_ATTRIBUTE),
    Map.entry("entity.other.attribute-name.id", DefaultLanguageHighlighterColors.MARKUP_ATTRIBUTE),
    Map.entry("entity.other.attribute-name.pseudo-class", DefaultLanguageHighlighterColors.METADATA),
    Map.entry("entity.other.attribute-name.pseudo-element", DefaultLanguageHighlighterColors.METADATA),
    Map.entry("entity.other.attribute-name.parent-selector", DefaultLanguageHighlighterColors.MARKUP_ATTRIBUTE),
    // A Vue or an HTML file embeds a stylesheet under `meta.embedded.block.css`, and a script under the same prefix.
    // The prefix is stripped before the rule lookup, so the entries above cover the inner scope.
    Map.entry("meta.embedded", DefaultLanguageHighlighterColors.TEMPLATE_LANGUAGE_COLOR),
    Map.entry("meta.property-value", DefaultLanguageHighlighterColors.STRING),
    Map.entry("punctuation.separator", DefaultLanguageHighlighterColors.DOT),
    Map.entry("punctuation.terminator", DefaultLanguageHighlighterColors.DOT),
    Map.entry("punctuation.section.property-list", DefaultLanguageHighlighterColors.BRACES),
    Map.entry("text source", DefaultLanguageHighlighterColors.TEMPLATE_LANGUAGE_COLOR)
  );

  public Set<CharSequence> getAllDefaultKeys() {
    return DEFAULT_HIGHLIGHTING_RULES.keySet();
  }

  public TextAttributesKey getTextAttributesKey(CharSequence selector) {
    return DEFAULT_HIGHLIGHTING_RULES.getOrDefault(selector, HighlighterColors.TEXT);
  }
}
