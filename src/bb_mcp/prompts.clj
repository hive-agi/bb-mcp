(ns bb-mcp.prompts
  "MCP prompts: the short entry points this server offers (`prompts/list`,
   `prompts/get`).

   A prompt is a message handed to the model, never a tool call: it says
   what to do FIRST. Every MCP client shows prompts as slash commands, which
   is why a beginner's first move is one of these. Each one stays short and
   points at the hive skills (`skill://...`, the MCP skills extension) for
   the longer form instead of restating them.

   The catalogue is data: a name, a description, the arguments a client asks
   for, and the messages `render` builds. Pure; nothing here does I/O."
  (:require [clojure.string :as str]))

(def skill-hint
  "Where a prompt sends a reader who wants the longer form, in two forms: the
   SEP-2640 skill URI (skill://<path>/SKILL.md) for a client that serves
   skills, and a `memory search` fallback that works on a server serving none."
  (str "Longer form: if your client lists skills, open hive-getting-started "
       "(skill://hive-getting-started/SKILL.md); otherwise call "
       "memory command=\"search\" query=\"getting started\"."))

(def max-text-chars
  "Longest prompt body this server sends, so a prompt never grows into a
   second copy of the skills. Held by the tests."
  1200)

(defn- msg
  "One PromptMessage: a user-role text content block. Pure."
  [text]
  {:role "user" :content {:type "text" :text text}})

(defn- arg
  "A PromptArgument descriptor. Pure."
  [name description required?]
  {:name name :description description :required (boolean required?)})

(defn- start-text
  "The first-run tour: what hive is, a health check, the catchup that loads
   context, and the three calls that carry a session, each spelled as the
   tool call it is. Pure."
  [_args]
  (str "Hive is an MCP server whose tools each take a `command`; "
       "`command=\"help\"` on any of them lists its verbs.\n\n"
       "1. Check the machine: call project command=\"config doctor\" and fix or report "
       "what it lists.\n"
       "2. Load context: call project command=\"workflow catchup\" directory=<repo> for "
       "the repo you are working in.\n"
       "3. Three calls carry a session: project command=\"workflow catchup\" (what "
       "happened), memory command=\"search\" query=\"<topic>\" and memory command=\"add\" "
       "(what hive knows), project command=\"kanban list\" (what is open). Close with "
       "project command=\"workflow wrap\".\n\n"
       skill-hint))

(defn- catchup-text
  "The catchup prompt, naming DIRECTORY when the caller gave one. Pure."
  [{:keys [directory]}]
  (let [where (if (str/blank? (str directory)) "<repo you are working in>" directory)]
    (str "Call `project command=\"workflow catchup\" directory=" where "` to load what "
         "happened, what is open and which conventions apply in that repo.\n\n"
         "- Start there: catchup is how a session knows its context; do not guess from "
         "the working tree alone.\n"
         "- Track the work you find or start with project command=\"kanban list\".\n\n"
         skill-hint)))

(defn- wrap-text
  "The end-of-session prompt. Pure."
  [_args]
  (str "Call `project command=\"workflow wrap\"` to close the session: it crystallizes what "
       "was learned into hive memory and the knowledge graph.\n\n"
       "Before you wrap: commit your work, and leave the kanban card you worked on in "
       "review, naming the evidence (tests, PR).\n\n"
       skill-hint))

(def prompts
  "The prompts this server lists, in the order `prompts/list` sends them."
  [{:name "hive-start"
    :description
    "New to hive? First-run tour: health, catchup, and the three verbs that carry a session."
    :arguments []
    :messages start-text}
   {:name "hive-catchup"
    :description "Restore a session's context from hive memory for one repo."
    :arguments [(arg "directory" "Repo directory to catch up on. Default: the repo you are working in." false)]
    :messages catchup-text}
   {:name "hive-wrap"
    :description "End the session: crystallize what was learned and leave the work in review."
    :arguments []
    :messages wrap-text}])

(defn names
  "The prompt names, in list order. Pure."
  []
  (mapv :name prompts))

(defn descriptors
  "The public descriptors `prompts/list` sends: name, description and the
   argument list, and nothing of the rendering. Pure."
  []
  (mapv #(select-keys % [:name :description :arguments]) prompts))

(defn- argument-map
  "The arguments a request sent, keyed by keyword NAME, whether the JSON
   decoder kept the keys as strings or made them keywords. nil, or anything
   that is not a map, is no arguments at all. Pure."
  [arguments]
  (if (map? arguments)
    (into {} (map (fn [[k v]] [(keyword (if (keyword? k) (name k) (str k))) v])) arguments)
    {}))

(defn- present?
  "True when ARGUMENTS holds a non-blank value for the argument KEY. Pure."
  [arguments key]
  (let [v (get arguments key)]
    (and (some? v) (not (str/blank? (str v))))))

(defn render
  "The GetPromptResult `name` with `arguments` asks for, or an error value
   {:error :unknown-prompt | :missing-argument | :invalid-name :message str}.
   Pure."
  [name arguments]
  (cond
    (not (string? name))
    {:error :invalid-name
     :message "prompts/get needs a prompt name string"}

    :else
    (if-let [prompt (some #(when (= name (:name %)) %) prompts)]
      (let [args (argument-map arguments)
            missing (->> (:arguments prompt)
                         (remove #(present? args (keyword (:name %))))
                         (filter :required)
                         (map :name)
                         first)]
        (if missing
          {:error :missing-argument
           :message (str "Prompt " name " requires argument: " missing)}
          {:description (:description prompt)
           :messages [(msg ((:messages prompt) args))]}))
      {:error :unknown-prompt
       :message (str "Unknown prompt: " name ". Known prompts: " (str/join ", " (names)))
       :data {:name name :known (names)}})))
