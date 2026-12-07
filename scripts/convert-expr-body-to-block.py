#!/usr/bin/env python3
"""
Convert Kotlin expression-body functions (`fun ... = ...`) to block-body functions (`fun ... { ... }`).

Usage:
  python TabooLib/scripts/convert-expr-body-to-block.py --inspect TabooLib/common TabooLib/platform
  python TabooLib/scripts/convert-expr-body-to-block.py --dry-run TabooLib/common TabooLib/platform
  python TabooLib/scripts/convert-expr-body-to-block.py TabooLib/common TabooLib/platform
"""

from __future__ import annotations

import argparse
import pathlib
import sys
from dataclasses import dataclass


@dataclass
class Token:
    kind: str   # IDENT, NUMBER, STRING, CHAR, COMMENT, WS, NEWLINE, OP
    text: str
    start: int
    end: int


MULTI_CHAR_OPS = (
    '===', '!==', '..<', '?:', '?.', '->', '::', '..', '<=', '>=', '==', '!=', '&&', '||', 'as?'
)

LINE_END_CONT_OPS = {
    '=', '+', '-', '*', '/', '%', '&&', '||', '?:', '==', '!=', '===', '!==',
    '<', '<=', '>', '>=', '..', '..<', '->', '.', '?.', '::', ':', ',', 'as?', '!in', '!is', '!',
}

LINE_END_CONT_IDENTS = {
    'if', 'else', 'when', 'try', 'catch', 'finally', 'return', 'throw',
    'in', 'is', 'as', 'to', 'and', 'or', 'xor', 'shl', 'shr', 'ushr', 'until', 'downTo', 'step', 'by',
}

LINE_START_CONT_OPS = {
    '.', '?.', '?:', '&&', '||', '+', '-', '*', '/', '%', '==', '!=', '===', '!==',
    '<', '<=', '>', '>=', '..', '..<', 'as?', '!in', '!is',
}

LINE_START_CONT_IDENTS = {
    'else', 'catch', 'finally', 'in', 'is', 'as', 'to', 'and', 'or', 'xor',
    'shl', 'shr', 'ushr', 'until', 'downTo', 'step',
}


def tokenize(src: str) -> list[Token]:
    tokens: list[Token] = []
    i = 0
    n = len(src)
    while i < n:
        c = src[i]
        # Nested block comment
        if c == '/' and i + 1 < n and src[i + 1] == '*':
            start = i
            i += 2
            depth = 1
            while i < n and depth > 0:
                if src[i] == '/' and i + 1 < n and src[i + 1] == '*':
                    depth += 1
                    i += 2
                elif src[i] == '*' and i + 1 < n and src[i + 1] == '/':
                    depth -= 1
                    i += 2
                else:
                    i += 1
            tokens.append(Token('COMMENT', src[start:i], start, i))
            continue

        # Line comment
        if c == '/' and i + 1 < n and src[i + 1] == '/':
            start = i
            j = src.find('\n', i)
            if j == -1:
                j = n
            elif j > start and src[j - 1] == '\r':
                j -= 1
            tokens.append(Token('COMMENT', src[start:j], start, j))
            i = j
            continue

        # Raw string """..."""
        if c == '"' and src[i:i + 3] == '"""':
            start = i
            i += 3
            while i < n:
                if src[i:i + 3] == '"""':
                    i += 3
                    while i < n and src[i] == '"':
                        i += 1
                    break
                i += 1
            tokens.append(Token('STRING', src[start:i], start, i))
            continue

        # Normal string with ${...} template handling
        if c == '"':
            start = i
            i = _scan_string(src, i)
            tokens.append(Token('STRING', src[start:i], start, i))
            continue

        # Char literal
        if c == "'":
            start = i
            i += 1
            while i < n:
                if src[i] == '\\' and i + 1 < n:
                    i += 2
                elif src[i] == "'":
                    i += 1
                    break
                else:
                    i += 1
            tokens.append(Token('CHAR', src[start:i], start, i))
            continue

        # Backtick identifier
        if c == '`':
            start = i
            j = src.find('`', i + 1)
            if j == -1:
                j = n - 1
            tokens.append(Token('IDENT', src[start:j + 1], start, j + 1))
            i = j + 1
            continue

        # Newline
        if c == '\r':
            if i + 1 < n and src[i + 1] == '\n':
                tokens.append(Token('NEWLINE', '\r\n', i, i + 2))
                i += 2
            else:
                tokens.append(Token('NEWLINE', '\r', i, i + 1))
                i += 1
            continue
        if c == '\n':
            tokens.append(Token('NEWLINE', '\n', i, i + 1))
            i += 1
            continue

        # Horizontal whitespace
        if c in ' \t':
            start = i
            while i < n and src[i] in ' \t':
                i += 1
            tokens.append(Token('WS', src[start:i], start, i))
            continue

        # !in / !is operators
        if c == '!':
            if src.startswith('!in', i) and (i + 3 >= n or not (src[i + 3].isalnum() or src[i + 3] == '_')):
                tokens.append(Token('OP', '!in', i, i + 3))
                i += 3
                continue
            if src.startswith('!is', i) and (i + 3 >= n or not (src[i + 3].isalnum() or src[i + 3] == '_')):
                tokens.append(Token('OP', '!is', i, i + 3))
                i += 3
                continue

        # Multi-char operators (check before ident for `as?`)
        matched = False
        for op in MULTI_CHAR_OPS:
            if src.startswith(op, i):
                tokens.append(Token('OP', op, i, i + len(op)))
                i += len(op)
                matched = True
                break
        if matched:
            continue

        # Identifier
        if c.isalpha() or c == '_':
            start = i
            while i < n and (src[i].isalnum() or src[i] == '_'):
                i += 1
            tokens.append(Token('IDENT', src[start:i], start, i))
            continue

        # Number
        if c.isdigit():
            start = i
            while i < n and (src[i].isalnum() or src[i] == '_'):
                i += 1
            tokens.append(Token('NUMBER', src[start:i], start, i))
            continue

        tokens.append(Token('OP', c, i, i + 1))
        i += 1
    return tokens


def _scan_string(src: str, start: int) -> int:
    n = len(src)
    i = start + 1
    while i < n:
        c = src[i]
        if c == '\\' and i + 1 < n:
            i += 2
        elif c == '$' and i + 1 < n and src[i + 1] == '{':
            i += 2
            depth = 1
            while i < n and depth > 0:
                tc = src[i]
                if tc == '{':
                    depth += 1
                    i += 1
                elif tc == '}':
                    depth -= 1
                    i += 1
                elif tc == '"':
                    if src[i:i + 3] == '"""':
                        i += 3
                        while i < n and src[i:i + 3] != '"""':
                            i += 1
                        if i < n:
                            i += 3
                    else:
                        i = _scan_string(src, i)
                elif tc == "'":
                    i += 1
                    while i < n:
                        if src[i] == '\\' and i + 1 < n:
                            i += 2
                        elif src[i] == "'":
                            i += 1
                            break
                        else:
                            i += 1
                elif tc == '/' and i + 1 < n and src[i + 1] == '/':
                    j = src.find('\n', i)
                    i = n if j == -1 else j + 1
                elif tc == '/' and i + 1 < n and src[i + 1] == '*':
                    i += 2
                    cd = 1
                    while i < n and cd > 0:
                        if src[i:i + 2] == '/*':
                            cd += 1
                            i += 2
                        elif src[i:i + 2] == '*/':
                            cd -= 1
                            i += 2
                        else:
                            i += 1
                else:
                    i += 1
        elif c == '"':
            return i + 1
        else:
            i += 1
    return i


def next_sig(tokens: list[Token], idx: int) -> int:
    while idx < len(tokens) and tokens[idx].kind in ('WS', 'NEWLINE', 'COMMENT'):
        idx += 1
    return idx


def prev_sig(tokens: list[Token], idx: int) -> int:
    while idx >= 0 and tokens[idx].kind in ('WS', 'NEWLINE', 'COMMENT'):
        idx -= 1
    return idx


def skip_balanced(tokens: list[Token], idx: int, open_ch: str, close_ch: str) -> int:
    depth = 0
    while idx < len(tokens):
        t = tokens[idx]
        if t.kind == 'OP' and t.text == open_ch:
            depth += 1
        elif t.kind == 'OP' and t.text == close_ch:
            depth -= 1
            if depth == 0:
                return idx + 1
        idx += 1
    return idx


@dataclass
class ExprFunMatch:
    fun_idx: int
    eq_idx: int
    body_start_tok: int      # first non-WS/non-NEWLINE token after `=` (may be COMMENT or expr token)
    body_end_tok: int        # exclusive token index of expression body (excluding trailing whitespace/newline)
    ret_type: str | None     # explicit return type text, or None if omitted
    header_end_pos: int      # char offset right after last token before `=`
    body_end_pos: int        # char offset right after last token of expression body
    line_no: int
    name_preview: str


def find_expr_body_end(tokens: list[Token], eq_idx: int) -> tuple[int, int]:
    """Return (first_body_token_idx, last_body_token_exclusive_idx)."""
    n = len(tokens)
    i = eq_idx + 1
    while i < n and tokens[i].kind in ('WS', 'NEWLINE'):
        i += 1
    first_tok = i

    paren = 0
    bracket = 0
    brace = 0
    expr_started = False
    awaiting_branch = False
    last_sig_idx = -1
    last_body_tok = first_tok  # exclusive

    i = eq_idx + 1
    while i < n:
        t = tokens[i]

        if paren == 0 and bracket == 0 and brace == 0:
            if t.kind == 'OP' and t.text in ('}', ';'):
                break

            if t.kind == 'NEWLINE':
                if not expr_started or awaiting_branch:
                    i += 1
                    continue
                nxt = next_sig(tokens, i + 1)
                if nxt >= n:
                    break
                nt = tokens[nxt]
                if nt.kind == 'OP' and nt.text in ('}', ';'):
                    break
                pt = tokens[last_sig_idx] if last_sig_idx >= 0 else None
                cont = False
                if pt is not None:
                    if pt.kind == 'OP' and pt.text in LINE_END_CONT_OPS:
                        cont = True
                    elif pt.kind == 'IDENT' and pt.text in LINE_END_CONT_IDENTS:
                        cont = True
                if not cont:
                    if nt.kind == 'OP' and nt.text in LINE_START_CONT_OPS:
                        cont = True
                    elif nt.kind == 'IDENT' and nt.text in LINE_START_CONT_IDENTS:
                        cont = True
                    elif nt.kind == 'OP' and nt.text == '{' and pt is not None and (
                        (pt.kind == 'OP' and pt.text == ')') or pt.kind == 'IDENT'
                    ):
                        cont = True
                if cont:
                    i += 1
                    continue
                break

            # Track `if (...) <expr> else <expr>` at top-level
            if t.kind == 'IDENT' and t.text == 'if':
                expr_started = True
                last_sig_idx = i
                last_body_tok = i + 1
                j = next_sig(tokens, i + 1)
                if j < n and tokens[j].kind == 'OP' and tokens[j].text == '(':
                    end_p = skip_balanced(tokens, j, '(', ')')
                    last_sig_idx = end_p - 1
                    last_body_tok = end_p
                    awaiting_branch = True
                    i = end_p
                    continue
            elif t.kind == 'IDENT' and t.text == 'else':
                last_sig_idx = i
                last_body_tok = i + 1
                awaiting_branch = True
                i += 1
                continue
            elif t.kind == 'IDENT' and t.text == 'when':
                expr_started = True
                awaiting_branch = False
                last_sig_idx = i
                last_body_tok = i + 1
                j = next_sig(tokens, i + 1)
                if j < n and tokens[j].kind == 'OP' and tokens[j].text == '(':
                    end_p = skip_balanced(tokens, j, '(', ')')
                    last_sig_idx = end_p - 1
                    last_body_tok = end_p
                    awaiting_branch = True
                    i = end_p
                    continue
                awaiting_branch = True
                i += 1
                continue

        if t.kind == 'OP':
            if t.text == '(':
                paren += 1
            elif t.text == ')':
                if paren > 0:
                    paren -= 1
            elif t.text == '[':
                bracket += 1
            elif t.text == ']':
                if bracket > 0:
                    bracket -= 1
            elif t.text == '{':
                brace += 1
            elif t.text == '}':
                if brace > 0:
                    brace -= 1

        if t.kind not in ('WS', 'NEWLINE', 'COMMENT'):
            expr_started = True
            if paren == 0 and bracket == 0 and brace == 0:
                awaiting_branch = False
            last_sig_idx = i
            last_body_tok = i + 1
        elif t.kind == 'COMMENT' and expr_started:
            # Keep same-line trailing comment if it is on the last line of the expression
            if paren > 0 or bracket > 0 or brace > 0:
                last_body_tok = i + 1
            else:
                # Include comment if it sits on the same line as last_sig_idx
                has_nl_between = any(tokens[k].kind == 'NEWLINE' for k in range(last_sig_idx + 1, i))
                if not has_nl_between:
                    last_body_tok = i + 1

        i += 1

    return first_tok, last_body_tok


def find_expr_functions(src: str) -> list[ExprFunMatch]:
    tokens = tokenize(src)
    matches: list[ExprFunMatch] = []
    n = len(tokens)
    i = 0
    while i < n:
        if tokens[i].kind == 'IDENT' and tokens[i].text == 'fun':
            # Make sure this isn't member access like `.fun` or `::fun`
            ps = prev_sig(tokens, i - 1)
            if ps >= 0 and tokens[ps].kind == 'OP' and tokens[ps].text in ('.', '?.', '::'):
                i += 1
                continue

            fun_idx = i
            j = next_sig(tokens, i + 1)
            if j >= n:
                break
            # Skip `fun interface`
            if tokens[j].kind == 'IDENT' and tokens[j].text == 'interface':
                i = j + 1
                continue
            # Optional type params `<...>`
            if tokens[j].kind == 'OP' and tokens[j].text == '<':
                j = skip_balanced(tokens, j, '<', '>')
                j = next_sig(tokens, j)
            if j >= n:
                break

            # Distinguish anonymous `fun(...)` from receiver `(Type).name(...)`
            if tokens[j].kind == 'OP' and tokens[j].text == '(':
                k = skip_balanced(tokens, j, '(', ')')
                k2 = next_sig(tokens, k)
                if k2 < n and tokens[k2].kind == 'OP' and tokens[k2].text == '.':
                    j = next_sig(tokens, k2 + 1)
                else:
                    i = fun_idx + 1
                    continue

            name_start = tokens[j].start
            # Scan receiver and function name up to parameter list `(`
            valid_header = True
            while j < n and not (tokens[j].kind == 'OP' and tokens[j].text == '('):
                if tokens[j].kind == 'OP' and tokens[j].text == '<':
                    j = skip_balanced(tokens, j, '<', '>')
                elif tokens[j].kind == 'OP' and tokens[j].text in ('{', '}', '=', ';'):
                    valid_header = False
                    break
                else:
                    j += 1
            if not valid_header or j >= n or not (tokens[j].kind == 'OP' and tokens[j].text == '('):
                i = fun_idx + 1
                continue

            name_preview = src[name_start:tokens[j].start].strip()
            # Skip parameter list `(...)`
            j = skip_balanced(tokens, j, '(', ')')
            j = next_sig(tokens, j)

            # Optional return type `: ...`
            ret_type: str | None = None
            if j < n and tokens[j].kind == 'OP' and tokens[j].text == ':':
                j = next_sig(tokens, j + 1)
                if j >= n:
                    break
                ret_start = tokens[j].start
                dp = da = db = 0
                last_ret_end = ret_start
                while j < n:
                    t = tokens[j]
                    if t.kind == 'OP':
                        if t.text == '(':
                            dp += 1
                        elif t.text == ')':
                            dp -= 1
                        elif t.text == '<':
                            da += 1
                        elif t.text == '>':
                            if da > 0:
                                da -= 1
                        elif t.text == '[':
                            db += 1
                        elif t.text == ']':
                            db -= 1
                        elif dp == 0 and da == 0 and db == 0 and t.text in ('=', '{', ';', '}'):
                            break
                    elif t.kind == 'IDENT' and dp == 0 and da == 0 and db == 0 and t.text == 'where':
                        break
                    elif t.kind == 'NEWLINE' and dp == 0 and da == 0 and db == 0:
                        nj = next_sig(tokens, j + 1)
                        if nj >= n:
                            break
                        nt = tokens[nj]
                        if not (
                            (nt.kind == 'OP' and nt.text in ('=', '{', '.', '->', '?'))
                            or (nt.kind == 'IDENT' and nt.text == 'where')
                        ):
                            break
                    if t.kind not in ('WS', 'NEWLINE', 'COMMENT'):
                        last_ret_end = t.end
                    j += 1
                ret_type = src[ret_start:last_ret_end].strip()

            # Optional `where` clause
            if j < n and tokens[j].kind == 'IDENT' and tokens[j].text == 'where':
                while j < n and not (tokens[j].kind == 'OP' and tokens[j].text in ('=', '{', ';', '}')):
                    if tokens[j].kind == 'OP' and tokens[j].text == '<':
                        j = skip_balanced(tokens, j, '<', '>')
                    else:
                        j += 1

            # Skip whitespace/newlines before `=` (only if `=` is next significant token)
            j = next_sig(tokens, j)
            if j < n and tokens[j].kind == 'OP' and tokens[j].text == '=':
                eq_idx = j
                hdr_prev = prev_sig(tokens, eq_idx - 1)
                header_end_pos = tokens[hdr_prev].end if hdr_prev >= 0 else tokens[eq_idx].start
                body_start_tok, body_end_tok = find_expr_body_end(tokens, eq_idx)
                if body_end_tok > body_start_tok:
                    body_end_pos = tokens[body_end_tok - 1].end
                    line_no = src.count('\n', 0, tokens[fun_idx].start) + 1
                    matches.append(ExprFunMatch(
                        fun_idx=fun_idx,
                        eq_idx=eq_idx,
                        body_start_tok=body_start_tok,
                        body_end_tok=body_end_tok,
                        ret_type=ret_type,
                        header_end_pos=header_end_pos,
                        body_end_pos=body_end_pos,
                        line_no=line_no,
                        name_preview=name_preview,
                    ))
                i = eq_idx + 1
                continue

            i = fun_idx + 1
            continue
        i += 1
    return matches


def line_indent_of(src: str, pos: int) -> str:
    line_start = src.rfind('\n', 0, pos) + 1
    i = line_start
    while i < len(src) and src[i] in ' \t':
        i += 1
    return src[line_start:i]


def detect_newline(src: str) -> str:
    return '\r\n' if '\r\n' in src else '\n'


def first_code_token_text(tokens: list[Token], start: int, end: int) -> str:
    for idx in range(start, end):
        if tokens[idx].kind not in ('WS', 'NEWLINE', 'COMMENT'):
            return tokens[idx].text
    return ''


def is_single_unit_literal(tokens: list[Token], start: int, end: int) -> bool:
    code = [tokens[idx] for idx in range(start, end) if tokens[idx].kind not in ('WS', 'NEWLINE', 'COMMENT')]
    return len(code) == 1 and code[0].kind == 'IDENT' and code[0].text == 'Unit'


def infer_safe_return_type(tokens: list[Token], m: ExprFunMatch) -> tuple[str | None, bool, bool]:
    """
    For expression-body functions without an explicit return type, infer safe well-known cases.
    Returns (explicit_type_to_insert, add_return, handled).
    """
    if is_single_unit_literal(tokens, m.body_start_tok, m.body_end_tok):
        return None, False, True

    first_kw = first_code_token_text(tokens, m.body_start_tok, m.body_end_tok)
    if first_kw == 'throw':
        return None, False, True

    code_tokens = [
        tokens[idx] for idx in range(m.body_start_tok, m.body_end_tok)
        if tokens[idx].kind not in ('WS', 'NEWLINE', 'COMMENT')
    ]
    if len(code_tokens) == 1 and code_tokens[0].kind == 'IDENT' and code_tokens[0].text in ('true', 'false'):
        return 'Boolean', True, True

    # Well-known standard override signatures
    prev = prev_sig(tokens, m.fun_idx - 1)
    is_override = False
    scan = prev
    while scan >= 0 and tokens[scan].kind == 'IDENT' and tokens[scan].text in (
        'override', 'public', 'private', 'protected', 'internal', 'open', 'final',
        'inline', 'operator', 'infix', 'suspend', 'tailrec', 'actual', 'synchronized',
    ):
        if tokens[scan].text == 'override':
            is_override = True
            break
        scan = prev_sig(tokens, scan - 1)

    if is_override:
        if m.name_preview == 'toString':
            return 'String', True, True
        if m.name_preview in ('equals', 'hasNext', 'isInitialized'):
            return 'Boolean', True, True
        if m.name_preview == 'hashCode':
            return 'Int', True, True

    return None, False, False


def format_block_replacement(
    src: str,
    tokens: list[Token],
    m: ExprFunMatch,
    add_return: bool,
    explicit_ret_insert: str | None = None,
) -> str:
    if is_single_unit_literal(tokens, m.body_start_tok, m.body_end_tok) and (m.ret_type is None or m.ret_type == 'Unit'):
        return ' {}'

    nl = detect_newline(src)
    base_indent = line_indent_of(src, tokens[m.fun_idx].start)
    indent_unit = '\t' if '\t' in base_indent else '    '
    body_indent = base_indent + indent_unit

    eq_end = tokens[m.eq_idx].end
    body_start_pos = tokens[m.body_start_tok].start
    between_eq_and_body = src[eq_end:body_start_pos]
    was_multiline_after_eq = '\n' in between_eq_and_body

    raw_body = src[body_start_pos:m.body_end_pos]
    lines = raw_body.splitlines()

    # Determine if expression starts with `throw` or `return` (no double return)
    first_kw = first_code_token_text(tokens, m.body_start_tok, m.body_end_tok)
    prefix = 'return ' if (add_return and first_kw not in ('throw', 'return')) else ''

    # Note: if body starts with a comment (e.g. `=\n // comment\n expr`), put `return ` on first non-comment line
    if len(lines) == 1:
        formatted_lines = [body_indent + prefix + lines[0].lstrip()]
    else:
        if was_multiline_after_eq:
            orig_first_indent = line_indent_of(src, body_start_pos)
            # Measure shift needed so orig_first_indent aligns to body_indent
            first_indent_len = len(orig_first_indent)
            target_len = len(body_indent)
            formatted_lines = []
            prefix_applied = False
            for idx, line in enumerate(lines):
                if idx == 0:
                    stripped = line.lstrip()
                    if not prefix_applied and not stripped.startswith('//') and not stripped.startswith('/*'):
                        formatted_lines.append(body_indent + prefix + stripped)
                        prefix_applied = True
                    else:
                        formatted_lines.append(body_indent + stripped)
                else:
                    if not line.strip():
                        formatted_lines.append('')
                        continue
                    cur_indent_len = len(line) - len(line.lstrip(' \t'))
                    delta = target_len - first_indent_len
                    if delta >= 0:
                        reindented = (indent_unit[0] * delta) + line
                    else:
                        remove = min(-delta, cur_indent_len)
                        reindented = line[remove:]
                    stripped = reindented.lstrip()
                    if not prefix_applied and not stripped.startswith('//') and not stripped.startswith('/*'):
                        lead = reindented[:len(reindented) - len(stripped)]
                        formatted_lines.append(lead + prefix + stripped)
                        prefix_applied = True
                    else:
                        formatted_lines.append(reindented)
        else:
            # First line started on the same line as `=`: e.g. `fun f(): Int = when (x) {\n    1 -> 2\n}`
            non_empty_sub = [ln for ln in lines[1:] if ln.strip()]
            min_sub_indent = min((len(ln) - len(ln.lstrip(' \t')) for ln in non_empty_sub), default=len(body_indent))
            # If subsequent lines are aligned with `base_indent` (e.g., closing `}` of `when`), shift by +indent_unit
            extra_shift = max(0, len(body_indent) - min_sub_indent)
            formatted_lines = [body_indent + prefix + lines[0].lstrip()]
            for line in lines[1:]:
                if not line.strip():
                    formatted_lines.append('')
                else:
                    formatted_lines.append((' ' * extra_shift) + line)

    ret_suffix = f': {explicit_ret_insert}' if explicit_ret_insert else ''
    return f'{ret_suffix} {{{nl}' + nl.join(formatted_lines) + f'{nl}{base_indent}}}'


def collect_kt_files(paths: list[str]) -> list[pathlib.Path]:
    files: list[pathlib.Path] = []
    for p in paths:
        path = pathlib.Path(p)
        if path.is_file() and path.suffix == '.kt':
            files.append(path)
        elif path.is_dir():
            for kt in sorted(path.rglob('*.kt')):
                # Only main sources when passing top-level module dirs
                parts = kt.parts
                if 'src' in parts and 'main' in parts and 'kotlin' in parts:
                    files.append(kt)
    return sorted(set(files))


def convert_source(
    src: str,
    skip_inferred: bool = True,
    inferred_unit_names: set[tuple[int, str]] | None = None,
) -> tuple[str, int, list[ExprFunMatch]]:
    """
    Convert expression-body functions iteratively (innermost/non-overlapping passes)
    so nested expression-body functions are also converted safely.
    """
    total_converted = 0
    skipped_inferred: list[ExprFunMatch] = []

    for _ in range(10):
        tokens = tokenize(src)
        matches = find_expr_functions(src)
        if not matches:
            break

        # Filter convertible matches: (match, add_return, explicit_ret_insert)
        convertible: list[tuple[ExprFunMatch, bool, str | None]] = []
        current_skipped: list[ExprFunMatch] = []
        for m in matches:
            if m.ret_type is None:
                inferred_type, add_ret, handled = infer_safe_return_type(tokens, m)
                if handled:
                    convertible.append((m, add_ret, inferred_type))
                elif skip_inferred:
                    current_skipped.append(m)
                else:
                    convertible.append((m, False, None))
            else:
                is_unit = m.ret_type == 'Unit'
                convertible.append((m, not is_unit, None))

        if not convertible:
            skipped_inferred = current_skipped
            break

        # Pick only innermost non-overlapping matches for this pass
        # A match A encloses B if A.header_end_pos < B.header_end_pos and B.body_end_pos <= A.body_end_pos
        chosen: list[tuple[ExprFunMatch, bool, str | None]] = []
        for idx, (m, add_ret, ret_ins) in enumerate(convertible):
            encloses_other = any(
                other.header_end_pos > m.header_end_pos and other.body_end_pos <= m.body_end_pos
                for j, (other, _, _) in enumerate(convertible) if j != idx
            )
            if not encloses_other:
                chosen.append((m, add_ret, ret_ins))

        # Apply edits from back to front so offsets remain valid
        chosen.sort(key=lambda triple: triple[0].header_end_pos, reverse=True)
        new_src = src
        for m, add_ret, ret_ins in chosen:
            repl = format_block_replacement(new_src, tokens, m, add_return=add_ret, explicit_ret_insert=ret_ins)
            new_src = new_src[:m.header_end_pos] + repl + new_src[m.body_end_pos:]
            total_converted += 1

        src = new_src
        skipped_inferred = current_skipped

    return src, total_converted, skipped_inferred


def main() -> int:
    parser = argparse.ArgumentParser(description='Convert Kotlin expression-body functions to block bodies.')
    parser.add_argument('paths', nargs='+', help='Directories or .kt files to process')
    parser.add_argument('--inspect', action='store_true', help='Inspect and classify all expression-body functions')
    parser.add_argument('--dry-run', action='store_true', help='Show changes without writing files')
    parser.add_argument('--check', action='store_true', help='Exit non-zero if any expression-body functions remain')
    parser.add_argument('--include-inferred-as-unit', action='store_true',
                        help='Also convert functions without explicit return type as Unit block bodies')
    args = parser.parse_args()

    files = collect_kt_files(args.paths)

    if args.inspect:
        with_non_unit = []
        with_unit = []
        without_ret = []
        for f in files:
            src = f.read_text(encoding='utf-8')
            for m in find_expr_functions(src):
                if m.ret_type is None:
                    without_ret.append((f, m))
                elif m.ret_type == 'Unit':
                    with_unit.append((f, m))
                else:
                    with_non_unit.append((f, m))
        print(f'Files scanned: {len(files)}')
        print(f'Explicit non-Unit: {len(with_non_unit)}')
        print(f'Explicit Unit:     {len(with_unit)}')
        print(f'Inferred (no :T):  {len(without_ret)}')
        print('\n=== INFERRED RETURN TYPE (NO EXPLICIT : T) ===')
        for f, m in without_ret:
            src = f.read_text(encoding='utf-8')
            snippet = src[m.header_end_pos:m.body_end_pos].strip().replace('\n', ' \\n ')
            if len(snippet) > 100:
                snippet = snippet[:100] + '...'
            print(f'  {f}:{m.line_no}  fun {m.name_preview}(...) {snippet}')
        print('\n=== EXPLICIT UNIT ===')
        for f, m in with_unit:
            print(f'  {f}:{m.line_no}  fun {m.name_preview}(...): Unit')
        return 0

    changed_files = 0
    total_converted = 0
    remaining_inferred = 0

    for f in files:
        src = f.read_text(encoding='utf-8')
        new_src, count, skipped = convert_source(src, skip_inferred=not args.include_inferred_as_unit)
        remaining_inferred += len(skipped)
        if count > 0 and new_src != src:
            changed_files += 1
            total_converted += count
            if not args.dry_run and not args.check:
                f.write_text(new_src, encoding='utf-8')
            else:
                print(f'[WOULD CHANGE] {f}: {count} function(s)')

    print(f'Files changed: {changed_files}, functions converted: {total_converted}, skipped (inferred return type): {remaining_inferred}')
    if args.check and (total_converted > 0 or remaining_inferred > 0):
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
