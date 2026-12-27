#include "triggers.h"

#include <cctype>
#include <cstdlib>
#include <fstream>
#include <sstream>

#include "options.h"

namespace vlx {
namespace {

std::string Trim(const std::string& s) {
    size_t begin = 0;
    size_t end = s.size();
    while (begin < end && std::isspace(static_cast<unsigned char>(s[begin]))) begin++;
    while (end > begin && std::isspace(static_cast<unsigned char>(s[end - 1]))) end--;
    return s.substr(begin, end - begin);
}

std::string Lower(const std::string& s) {
    std::string out = s;
    for (char& c : out) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return out;
}

// Normalize configuration keys by ignoring case, underscores, hyphens, and spaces so
// heapUsage, heap_usage, heap-usage, and HEAPUSAGE are treated identically.
std::string Canonical(const std::string& s) {
    std::string out;
    for (char c : s) {
        if (c == '_' || c == '-' || c == ' ') continue;
        out.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(c))));
    }
    return out;
}

bool ParsePercent(const std::string& raw, int* out, std::string* error) {
    std::string text = Trim(raw);
    if (!text.empty() && text.back() == '%') text.pop_back();
    text = Trim(text);
    if (text.empty()) {
        *error = "threshold value is empty";
        return false;
    }
    for (char c : text) {
        if (std::isdigit(static_cast<unsigned char>(c)) == 0) {
            *error = "threshold must be an integer percentage, got: " + raw;
            return false;
        }
    }
    long value = std::strtol(text.c_str(), nullptr, 10);
    if (value <= 0 || value > 100) {
        *error = "threshold must be between 1 and 100, got: " + raw;
        return false;
    }
    *out = static_cast<int>(value);
    return true;
}

bool ParseBoolText(const std::string& raw, bool* out) {
    std::string v = Lower(Trim(raw));
    if (v.empty() || v == "true" || v == "yes" || v == "on" || v == "1") {
        *out = true;
        return true;
    }
    if (v == "false" || v == "no" || v == "off" || v == "0") {
        *out = false;
        return true;
    }
    return false;
}

bool ParseConditionKind(const std::string& raw, TriggerConditionKind* out, std::string* error) {
    std::string v = Canonical(raw);
    if (v == "jvmstart" || v == "start" || v == "startup") {
        *out = TriggerConditionKind::kJvmStart;
    } else if (v == "jvmexit" || v == "exit" || v == "shutdown") {
        *out = TriggerConditionKind::kJvmExit;
    } else if (v == "timer" || v == "interval") {
        *out = TriggerConditionKind::kTimer;
    } else if (v == "heapusage" || v == "heap") {
        *out = TriggerConditionKind::kHeapUsage;
    } else if (v == "cpuload" || v == "cpu") {
        *out = TriggerConditionKind::kCpuLoad;
    } else if (v == "oom" || v == "outofmemory" || v == "resourceexhausted") {
        *out = TriggerConditionKind::kOutOfMemory;
    } else if (v == "methodcall" || v == "method" || v == "invocation") {
        *out = TriggerConditionKind::kMethodCall;
    } else {
        *error = "unknown trigger condition: " + raw +
                 " (valid options: jvmStart / jvmExit / timer / heapUsage / cpuLoad / oom / "
                 "methodCall)";
        return false;
    }
    return true;
}

bool ParseRecordingTarget(const std::string& raw, RecordingTarget* out, std::string* error) {
    std::string v = Canonical(raw);
    if (v.empty() || v == "all") {
        *out = RecordingTarget::kAll;
    } else if (v == "cpu") {
        *out = RecordingTarget::kCpu;
    } else if (v == "alloc" || v == "allocation" || v == "memory") {
        *out = RecordingTarget::kAlloc;
    } else if (v == "monitors" || v == "monitor" || v == "locks") {
        *out = RecordingTarget::kMonitors;
    } else if (v == "probes" || v == "probe") {
        *out = RecordingTarget::kProbes;
    } else if (v == "telemetry") {
        *out = RecordingTarget::kTelemetry;
    } else {
        *error = "unknown recording target: " + raw +
                 " (valid options: all / cpu / alloc / monitors / probes / telemetry)";
        return false;
    }
    return true;
}

bool ParseActionKind(const std::string& raw, TriggerActionKind* out, std::string* error) {
    std::string v = Canonical(raw);
    if (v == "startrecording" || v == "start") {
        *out = TriggerActionKind::kStartRecording;
    } else if (v == "stoprecording" || v == "stop") {
        *out = TriggerActionKind::kStopRecording;
    } else if (v == "savesnapshot" || v == "snapshot" || v == "save") {
        *out = TriggerActionKind::kSaveSnapshot;
    } else if (v == "heapdump" || v == "heap") {
        *out = TriggerActionKind::kHeapDump;
    } else if (v == "markheap" || v == "heapmark") {
        // Do not alias "mark" here: "mark" is already an alias for bookmark.
        *out = TriggerActionKind::kMarkHeap;
    } else if (v == "unmarkheap" || v == "clearheapmark") {
        *out = TriggerActionKind::kUnmarkHeap;
    } else if (v == "threaddump" || v == "threads") {
        *out = TriggerActionKind::kThreadDump;
    } else if (v == "monitordump" || v == "monitors") {
        *out = TriggerActionKind::kMonitorDump;
    } else if (v == "bookmark" || v == "mark") {
        *out = TriggerActionKind::kBookmark;
    } else if (v == "sleep" || v == "wait") {
        *out = TriggerActionKind::kSleep;
    } else if (v == "print" || v == "log" || v == "message") {
        *out = TriggerActionKind::kPrint;
    } else if (v == "printmethodcall" || v == "printcall" || v == "printinvocation") {
        *out = TriggerActionKind::kPrintMethodCall;
    } else {
        *error = "unknown trigger action: " + raw;
        return false;
    }
    return true;
}

// Populate action-specific argument fields on TriggerAction.
bool FillActionArgument(TriggerAction* action, const std::string& arg, std::string* error) {
    switch (action->kind) {
        case TriggerActionKind::kStartRecording:
        case TriggerActionKind::kStopRecording:
            return ParseRecordingTarget(arg, &action->target, error);
        case TriggerActionKind::kSleep: {
            if (arg.empty()) {
                *error = "sleep requires a duration, e.g. sleep(2s)";
                return false;
            }
            if (!ParseDuration(arg, &action->nanos) || action->nanos < 0) {
                *error = "invalid sleep duration: " + arg;
                return false;
            }
            return true;
        }
        case TriggerActionKind::kPrintMethodCall: {
            // printMethodCall          -> log primitive arguments and String lengths only
            // printMethodCall(values)  -> also log String contents
            //
            // String contents are omitted by default because they may carry sensitive user data.
            std::string mode = Canonical(arg);
            if (mode.empty() || mode == "types") {
                action->print_arg_values = false;
                return true;
            }
            if (mode == "values" || mode == "full") {
                action->print_arg_values = true;
                return true;
            }
            *error = "printMethodCall argument must be 'values', got: " + arg;
            return false;
        }
        default:
            action->text = arg;
            return true;
    }
}

// Parse a single action expression such as "heapDump" or "saveSnapshot(captures/a.vlxsnap)".
bool ParseAction(const std::string& raw, TriggerAction* out, std::string* error) {
    std::string text = Trim(raw);
    if (text.empty()) {
        *error = "action is empty";
        return false;
    }
    std::string kind_text = text;
    std::string arg;
    size_t open = text.find('(');
    if (open != std::string::npos) {
        if (text.empty() || text.back() != ')') {
            *error = "unmatched parenthesis in action: " + text;
            return false;
        }
        kind_text = Trim(text.substr(0, open));
        arg = Trim(text.substr(open + 1, text.size() - open - 2));
    }
    if (!ParseActionKind(kind_text, &out->kind, error)) return false;
    return FillActionArgument(out, arg, error);
}

// Parse a pipe-delimited list of actions.
bool ParseActionList(const std::string& raw, std::vector<TriggerAction>* out, std::string* error) {
    size_t start = 0;
    while (start <= raw.size()) {
        size_t bar = raw.find('|', start);
        std::string piece =
            bar == std::string::npos ? raw.substr(start) : raw.substr(start, bar - start);
        piece = Trim(piece);
        if (!piece.empty()) {
            TriggerAction action;
            if (!ParseAction(piece, &action, error)) return false;
            out->push_back(action);
        }
        if (bar == std::string::npos) break;
        start = bar + 1;
    }
    return true;
}

// Apply a single key=value pair to a TriggerDefinition, shared by inline and YAML parsers.
bool ApplyField(TriggerDefinition* trigger, const std::string& key, const std::string& value,
                std::string* error) {
    std::string k = Canonical(key);
    if (k == "name") {
        trigger->name = value;
    } else if (k == "desc" || k == "description") {
        trigger->description = value;
    } else if (k == "enabled") {
        if (!ParseBoolText(value, &trigger->enabled)) {
            *error = "enabled must be true or false, got: " + value;
            return false;
        }
    } else if (k == "on" || k == "condition" || k == "type") {
        // Support shorthand like on=heapUsage>80% combining condition kind and threshold.
        std::string kind_text = value;
        size_t gt = value.find('>');
        if (gt != std::string::npos) {
            kind_text = Trim(value.substr(0, gt));
            if (!ParsePercent(value.substr(gt + 1), &trigger->condition.threshold_percent, error)) {
                return false;
            }
        }
        return ParseConditionKind(kind_text, &trigger->condition.kind, error);
    } else if (k == "method" || k == "target") {
        trigger->condition.method = value;
    } else if (k == "threshold") {
        return ParsePercent(value, &trigger->condition.threshold_percent, error);
    } else if (k == "interval" || k == "every" || k == "period") {
        if (!ParseDuration(value, &trigger->condition.interval_nanos) ||
            trigger->condition.interval_nanos <= 0) {
            *error = "invalid or non-positive interval: " + value;
            return false;
        }
    } else if (k == "delay") {
        if (!ParseDuration(value, &trigger->condition.delay_nanos) ||
            trigger->condition.delay_nanos < 0) {
            *error = "invalid delay: " + value;
            return false;
        }
    } else if (k == "limit" || k == "maxfires") {
        // Validate every character explicitly rather than relying on strtoll alone, which would
        // return 0 ("unlimited") on non-numeric text like "five".
        if (value.empty()) {
            *error = "limit is empty";
            return false;
        }
        for (char c : value) {
            if (std::isdigit(static_cast<unsigned char>(c)) == 0) {
                *error = "limit must be a non-negative integer, got: " + value;
                return false;
            }
        }
        trigger->limit = std::strtoll(value.c_str(), nullptr, 10);
    } else if (k == "cooldown") {
        if (!ParseDuration(value, &trigger->cooldown_nanos) || trigger->cooldown_nanos < 0) {
            *error = "invalid cooldown: " + value;
            return false;
        }
    } else if (k == "do" || k == "actions" || k == "action") {
        return ParseActionList(value, &trigger->actions, error);
    } else {
        *error = "unknown trigger field: " + key;
        return false;
    }
    return true;
}

// ---------------- Minimal YAML Subset Parser ----------------
//
// Supports indentation-based block mappings and sequences, single-line scalars, and `#` comments
// without pulling an external YAML dependency into the in-process native agent shared library.

struct YamlNode {
    enum class Type { kScalar, kMap, kSeq };
    Type type = Type::kScalar;
    std::string scalar;
    std::vector<std::pair<std::string, YamlNode>> map;
    std::vector<YamlNode> seq;

    const YamlNode* Find(const char* key) const {
        for (const auto& kv : map) {
            if (Canonical(kv.first) == Canonical(key)) return &kv.second;
        }
        return nullptr;
    }
};

struct YamlLine {
    int indent = 0;
    std::string text;
    int line_no = 0;
};

std::string StripComment(const std::string& raw) {
    bool in_single = false;
    bool in_double = false;
    for (size_t i = 0; i < raw.size(); i++) {
        char c = raw[i];
        if (c == '\'' && !in_double) in_single = !in_single;
        else if (c == '"' && !in_single) in_double = !in_double;
        else if (c == '#' && !in_single && !in_double) {
            // Treat '#' as a comment start only at start-of-line or after whitespace so '#' in paths is preserved.
            if (i == 0 || std::isspace(static_cast<unsigned char>(raw[i - 1])) != 0) {
                return raw.substr(0, i);
            }
        }
    }
    return raw;
}

std::string Unquote(const std::string& raw) {
    std::string s = Trim(raw);
    if (s.size() >= 2 && ((s.front() == '"' && s.back() == '"') ||
                          (s.front() == '\'' && s.back() == '\''))) {
        return s.substr(1, s.size() - 2);
    }
    return s;
}

// Tokenize YAML text into indented logical lines. Inline sequence entries like "- foo: bar"
// are split into a "-" marker line followed by "foo: bar" at foo's column offset so block
// parsing only needs to handle bare "-" sequence items and regular lines.
bool SplitYamlLines(const std::string& content, std::vector<YamlLine>* out, std::string* error) {
    std::istringstream in(content);
    std::string raw;
    int line_no = 0;
    while (std::getline(in, raw)) {
        line_no++;
        if (!raw.empty() && raw.back() == '\r') raw.pop_back();
        if (raw.find('\t') != std::string::npos) {
            *error = "line " + std::to_string(line_no) + " contains a tab; YAML indentation must use spaces";
            return false;
        }
        std::string body = StripComment(raw);
        size_t first = body.find_first_not_of(' ');
        if (first == std::string::npos) continue;  // Blank line
        int indent = static_cast<int>(first);
        std::string text = Trim(body.substr(first));
        if (text == "---") continue;  // Document separator

        if (text == "-" || (text.size() > 1 && text[0] == '-' && text[1] == ' ')) {
            out->push_back({indent, "-", line_no});
            if (text.size() > 1) {
                size_t rest = text.find_first_not_of(' ', 1);
                if (rest != std::string::npos) {
                    out->push_back({indent + static_cast<int>(rest), text.substr(rest), line_no});
                }
            }
        } else {
            out->push_back({indent, text, line_no});
        }
    }
    return true;
}

bool ParseYamlBlock(const std::vector<YamlLine>& lines, size_t* index, int indent, YamlNode* out,
                    std::string* error);

bool ParseYamlSeq(const std::vector<YamlLine>& lines, size_t* index, int indent, YamlNode* out,
                  std::string* error) {
    out->type = YamlNode::Type::kSeq;
    while (*index < lines.size() && lines[*index].indent == indent && lines[*index].text == "-") {
        int line_no = lines[*index].line_no;
        (*index)++;
        YamlNode item;
        if (*index < lines.size() && lines[*index].indent > indent) {
            if (!ParseYamlBlock(lines, index, lines[*index].indent, &item, error)) return false;
        } else {
            *error = "empty sequence item at line " + std::to_string(line_no);
            return false;
        }
        out->seq.push_back(std::move(item));
    }
    return true;
}

bool ParseYamlMap(const std::vector<YamlLine>& lines, size_t* index, int indent, YamlNode* out,
                  std::string* error) {
    out->type = YamlNode::Type::kMap;
    while (*index < lines.size() && lines[*index].indent == indent && lines[*index].text != "-") {
        const YamlLine& line = lines[*index];
        size_t colon = line.text.find(':');
        if (colon == std::string::npos) {
            *error = "line " + std::to_string(line.line_no) +
                     " is neither a 'key: value' entry nor a list item: " + line.text;
            return false;
        }
        std::string key = Trim(line.text.substr(0, colon));
        std::string rest = Trim(line.text.substr(colon + 1));
        (*index)++;

        YamlNode value;
        if (!rest.empty()) {
            value.type = YamlNode::Type::kScalar;
            value.scalar = Unquote(rest);
        } else if (*index < lines.size() && lines[*index].indent > indent) {
            if (!ParseYamlBlock(lines, index, lines[*index].indent, &value, error)) return false;
        } else if (*index < lines.size() && lines[*index].indent == indent &&
                   lines[*index].text == "-") {
            // Support indentless YAML sequences under a mapping key:
            //   triggers:
            //   - name: ...
            if (!ParseYamlSeq(lines, index, indent, &value, error)) return false;
        }
        out->map.emplace_back(key, std::move(value));
    }
    return true;
}

bool ParseYamlBlock(const std::vector<YamlLine>& lines, size_t* index, int indent, YamlNode* out,
                    std::string* error) {
    if (*index >= lines.size()) return true;
    if (lines[*index].text == "-") {
        return ParseYamlSeq(lines, index, indent, out, error);
    }
    // A single line without a colon (such as "- bookmark(warmup)" after splitting '-') is a scalar.
    if (lines[*index].text.find(':') == std::string::npos) {
        out->type = YamlNode::Type::kScalar;
        out->scalar = Unquote(lines[*index].text);
        (*index)++;
        return true;
    }
    return ParseYamlMap(lines, index, indent, out, error);
}

// Convert a parsed YAML mapping node into a TriggerDefinition.
// Accepts both flat condition fields (on / threshold / interval) and nested `condition:` blocks.
bool TriggerFromYaml(const YamlNode& node, TriggerDefinition* out, std::string* error) {
    if (node.type != YamlNode::Type::kMap) {
        *error = "trigger entry must be a key-value mapping";
        return false;
    }
    for (const auto& kv : node.map) {
        std::string key = Canonical(kv.first);
        if (key == "condition") {
            const YamlNode& cond = kv.second;
            if (cond.type == YamlNode::Type::kScalar) {
                if (!ApplyField(out, "on", cond.scalar, error)) return false;
                continue;
            }
            if (cond.type != YamlNode::Type::kMap) {
                *error = "condition must be either a condition name or a key-value mapping";
                return false;
            }
            for (const auto& ckv : cond.map) {
                if (ckv.second.type != YamlNode::Type::kScalar) {
                    *error = "condition." + ckv.first + " must be a single-line scalar";
                    return false;
                }
                if (!ApplyField(out, ckv.first, ckv.second.scalar, error)) return false;
            }
            continue;
        }
        if (key == "actions" || key == "action" || key == "do") {
            const YamlNode& acts = kv.second;
            if (acts.type == YamlNode::Type::kScalar) {
                if (!ParseActionList(acts.scalar, &out->actions, error)) return false;
                continue;
            }
            if (acts.type != YamlNode::Type::kSeq) {
                *error = "actions must be a sequence or pipe-delimited string";
                return false;
            }
            for (const YamlNode& item : acts.seq) {
                TriggerAction action;
                if (item.type == YamlNode::Type::kScalar) {
                    if (!ParseAction(item.scalar, &action, error)) return false;
                } else if (item.type == YamlNode::Type::kMap) {
                    const YamlNode* type = item.Find("type");
                    if (type == nullptr) type = item.Find("action");
                    if (type == nullptr || type->type != YamlNode::Type::kScalar) {
                        *error = "action mapping is missing 'type'";
                        return false;
                    }
                    if (!ParseActionKind(type->scalar, &action.kind, error)) return false;
                    // Accept common alias keys for the action argument in YAML mappings.
                    std::string arg;
                    bool has_arg = false;
                    for (const char* key_name : {"path", "name", "text", "message", "target",
                                                 "duration", "value", "arg"}) {
                        const YamlNode* v = item.Find(key_name);
                        if (v != nullptr && v->type == YamlNode::Type::kScalar) {
                            arg = v->scalar;
                            has_arg = true;
                            break;
                        }
                    }
                    if (has_arg && !FillActionArgument(&action, arg, error)) return false;
                    if (!has_arg && action.kind == TriggerActionKind::kSleep) {
                        *error = "sleep action requires 'duration'";
                        return false;
                    }
                } else {
                    *error = "invalid item in actions list";
                    return false;
                }
                out->actions.push_back(action);
            }
            continue;
        }
        if (kv.second.type != YamlNode::Type::kScalar) {
            *error = "field '" + kv.first + "' must be a single-line scalar";
            return false;
        }
        if (!ApplyField(out, kv.first, kv.second.scalar, error)) return false;
    }
    return true;
}

}  // namespace

bool TriggerConfig::HasSnapshotAction() const {
    for (const TriggerDefinition& t : triggers) {
        if (!t.enabled) continue;
        for (const TriggerAction& a : t.actions) {
            if (a.kind == TriggerActionKind::kSaveSnapshot) return true;
        }
    }
    return false;
}

bool ParseInlineTrigger(const std::string& spec, TriggerDefinition* out, std::string* error) {
    bool saw_condition = false;
    size_t start = 0;
    while (start <= spec.size()) {
        size_t semi = spec.find(';', start);
        std::string piece =
            semi == std::string::npos ? spec.substr(start) : spec.substr(start, semi - start);
        piece = Trim(piece);
        if (!piece.empty()) {
            size_t eq = piece.find('=');
            if (eq == std::string::npos) {
                // Treat a bare token without '=' as the condition name (e.g. trigger=jvmExit).
                if (!ApplyField(out, "on", piece, error)) return false;
                saw_condition = true;
            } else {
                std::string key = Trim(piece.substr(0, eq));
                std::string value = Trim(piece.substr(eq + 1));
                if (!ApplyField(out, key, value, error)) return false;
                std::string k = Canonical(key);
                if (k == "on" || k == "condition" || k == "type") saw_condition = true;
            }
        }
        if (semi == std::string::npos) break;
        start = semi + 1;
    }
    if (!saw_condition) {
        *error = "missing 'on=' trigger condition";
        return false;
    }
    if (out->name.empty()) {
        out->name = std::string("inline-") + TriggerConditionName(out->condition.kind);
    }
    return true;
}

bool LoadTriggerConfigFile(const std::string& path, TriggerConfig* out, std::string* error) {
    std::ifstream in(path, std::ios::binary);
    if (!in) {
        *error = "failed to open trigger config file: " + path;
        return false;
    }
    std::ostringstream buffer;
    buffer << in.rdbuf();
    std::string content = buffer.str();

    std::vector<YamlLine> lines;
    if (!SplitYamlLines(content, &lines, error)) {
        *error = path + ": " + *error;
        return false;
    }
    if (lines.empty()) {
        *error = path + ": trigger config file contains no triggers";
        return false;
    }

    size_t index = 0;
    YamlNode root;
    if (!ParseYamlBlock(lines, &index, lines[0].indent, &root, error)) {
        *error = path + ": " + *error;
        return false;
    }
    if (index != lines.size()) {
        *error = path + ": inconsistent indentation at line " + std::to_string(lines[index].line_no);
        return false;
    }

    // Allow either a top-level sequence of triggers or a top-level mapping with a `triggers:` sequence.
    const YamlNode* list = &root;
    if (root.type == YamlNode::Type::kMap) {
        const YamlNode* named = root.Find("triggers");
        if (named == nullptr) {
            *error = path + ": top-level YAML must be a 'triggers:' mapping or a trigger list";
            return false;
        }
        list = named;
    }
    if (list->type != YamlNode::Type::kSeq) {
        *error = path + ": 'triggers' must be a list";
        return false;
    }

    for (const YamlNode& item : list->seq) {
        TriggerDefinition trigger;
        if (!TriggerFromYaml(item, &trigger, error)) {
            *error = path + ": " + *error;
            return false;
        }
        if (trigger.name.empty()) {
            trigger.name = std::string("trigger-") + std::to_string(out->triggers.size() + 1);
        }
        out->triggers.push_back(std::move(trigger));
    }
    if (out->triggers.empty()) {
        *error = path + ": trigger config file contains no triggers";
        return false;
    }
    return true;
}

bool ValidateTriggerConfig(const TriggerConfig& config, std::string* error) {
    for (const TriggerDefinition& t : config.triggers) {
        const std::string where = "trigger '" + t.name + "'";
        if (t.actions.empty()) {
            *error = where + " has no actions configured";
            return false;
        }
        switch (t.condition.kind) {
            case TriggerConditionKind::kHeapUsage:
            case TriggerConditionKind::kCpuLoad:
                if (t.condition.threshold_percent <= 0) {
                    *error = where + " uses a threshold condition and requires threshold (e.g. threshold=80%)";
                    return false;
                }
                break;
            case TriggerConditionKind::kTimer:
                if (t.condition.interval_nanos <= 0) {
                    *error = where + " uses a timer condition and requires interval (e.g. interval=30s)";
                    return false;
                }
                if (t.condition.interval_nanos < 100LL * 1000 * 1000) {
                    *error = where + " interval must be at least 100ms";
                    return false;
                }
                break;
            case TriggerConditionKind::kMethodCall: {
                if (t.condition.method.empty()) {
                    *error = where + " uses methodCall and requires method "
                                     "(e.g. method=com.example.OrderService.place)";
                    return false;
                }
                // Require "ClassName.methodName" so an unqualified method name does not silently fail to match.
                size_t dot = t.condition.method.rfind('.');
                if (dot == std::string::npos || dot == 0 ||
                    dot == t.condition.method.size() - 1) {
                    *error = where + " method must be formatted as 'fully.qualified.ClassName.methodName', got: " +
                             t.condition.method;
                    return false;
                }
                break;
            }
            default:
                break;
        }
        for (const TriggerAction& a : t.actions) {
            // printMethodCall is meaningful only when paired with a methodCall condition.
            if (a.kind == TriggerActionKind::kPrintMethodCall &&
                t.condition.kind != TriggerConditionKind::kMethodCall) {
                *error = where + " configures printMethodCall, which is only valid with condition methodCall";
                return false;
            }
            if (a.kind == TriggerActionKind::kBookmark && a.text.empty()) {
                // Empty bookmark label defaults to the trigger's name at runtime.
                continue;
            }
            if (a.kind == TriggerActionKind::kSleep && a.nanos <= 0) {
                *error = where + " has a sleep action without a positive duration";
                return false;
            }
        }
    }
    return true;
}

const char* TriggerConditionName(TriggerConditionKind kind) {
    switch (kind) {
        case TriggerConditionKind::kJvmStart: return "jvmStart";
        case TriggerConditionKind::kJvmExit: return "jvmExit";
        case TriggerConditionKind::kTimer: return "timer";
        case TriggerConditionKind::kHeapUsage: return "heapUsage";
        case TriggerConditionKind::kCpuLoad: return "cpuLoad";
        case TriggerConditionKind::kOutOfMemory: return "oom";
        case TriggerConditionKind::kMethodCall: return "methodCall";
    }
    return "unknown";
}

const char* TriggerActionName(TriggerActionKind kind) {
    switch (kind) {
        case TriggerActionKind::kStartRecording: return "startRecording";
        case TriggerActionKind::kStopRecording: return "stopRecording";
        case TriggerActionKind::kSaveSnapshot: return "saveSnapshot";
        case TriggerActionKind::kHeapDump: return "heapDump";
        case TriggerActionKind::kMarkHeap: return "markHeap";
        case TriggerActionKind::kUnmarkHeap: return "unmarkHeap";
        case TriggerActionKind::kThreadDump: return "threadDump";
        case TriggerActionKind::kMonitorDump: return "monitorDump";
        case TriggerActionKind::kBookmark: return "bookmark";
        case TriggerActionKind::kSleep: return "sleep";
        case TriggerActionKind::kPrint: return "print";
        case TriggerActionKind::kPrintMethodCall: return "printMethodCall";
    }
    return "unknown";
}

std::string DescribeTrigger(const TriggerDefinition& trigger) {
    std::string s = "'" + trigger.name + "' condition=" + TriggerConditionName(trigger.condition.kind);
    if (trigger.condition.threshold_percent > 0) {
        s += " threshold=" + std::to_string(trigger.condition.threshold_percent) + "%";
    }
    if (trigger.condition.interval_nanos > 0) {
        s += " interval=" + std::to_string(trigger.condition.interval_nanos / 1000000) + "ms";
    }
    if (trigger.condition.delay_nanos > 0) {
        s += " delay=" + std::to_string(trigger.condition.delay_nanos / 1000000) + "ms";
    }
    if (trigger.limit > 0) s += " limit=" + std::to_string(trigger.limit);
    if (trigger.cooldown_nanos > 0) {
        s += " cooldown=" + std::to_string(trigger.cooldown_nanos / 1000000) + "ms";
    }
    s += " actions=";
    for (size_t i = 0; i < trigger.actions.size(); i++) {
        if (i > 0) s += "->";
        s += TriggerActionName(trigger.actions[i].kind);
        if (!trigger.actions[i].text.empty()) s += "(" + trigger.actions[i].text + ")";
    }
    if (!trigger.enabled) s += " (disabled)";
    return s;
}

}  // namespace vlx
