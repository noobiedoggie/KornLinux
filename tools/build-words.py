#!/usr/bin/env python3
"""Prépare les mots de la correction du petit clavier : tools/build-words.py

Fréquences : wordfreq (français et anglais). Mots justes : wfrench et SCOWL (anglais d'Amérique et d'Angleterre), pris dans Ubuntu.
Résultat, app/src/main/res/raw/words.bin, lu par Speller.kt :
  - un arbre de lettres, rangé niveau par niveau : les mots justes, avec leur fréquence dans chaque langue ;
  - un filtre de Bloom : mots rares, noms et argot, à laisser tels quels sans jamais les proposer.
"""
import gzip, hashlib, io, os, re, struct, subprocess, sys, tarfile, tempfile, unicodedata, urllib.request, zipfile

UBUNTU = "http://archive.ubuntu.com/ubuntu/pool/main/"
SOURCES = {
    "wordfreq": ("https://files.pythonhosted.org/packages/24/61/62835c475d69872d30689f284497853fe33fe1d6dd18f57346d13305861d/"
                 "wordfreq-3.1.1-py3-none-any.whl", "4b1c6ecffc6198be3396d5cf871c4423ca71c907c231348d352dd54d62b97473"),
    "french": (UBUNTU + "w/wfrench/wfrench_1.2.7-2_all.deb", "94179797acc35f82aa7c6d1c627c484ecca1e04465a7767e0a1825b4e925494a"),
    "american-english": (UBUNTU + "s/scowl/wamerican_2020.12.07-2_all.deb", "68dbe031e3fe3a63c50f7fd5d63c320879dab5a35ba86dd5ddd83905b080b0b4"),
    "british-english": (UBUNTU + "s/scowl/wbritish_2020.12.07-2_all.deb", "c505cc4145764132bdfc514409f053204b2d0d9e92c7c8bea2261d9fb15e9018"),
}
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app/src/main/res/raw/words.bin")
LETTERS = "abcdefghijklmnopqrstuvwxyzàâäæçéèêëîïôöœùûüÿñ'-"
WORD = re.compile(f"[{LETTERS}]+")

# Des mots justes que les dictionnaires n'ont pas.
MORE = {"fr": "appli applis infos perso tuto tutos ordi ordis smartphone smartphones mail mails wifi selfie selfies emoji emojis",
        "en": "app apps wifi emoji emojis onboard wellbeing"}
# À laisser tels quels, même près d'un mot courant.
CHAT = """mdr ptdr jsp tkt stp svp wsh wesh jpp bcp slt cc bjr dsl pk pcq pq qd tt ajd frr frérot tg oklm askip bg pb pbs rdv ptit ptite chui jsuis
jme jte jvais jveux ouais ouai nan nn tqt mtn auj vrm grv chelou relou meuf keuf lol lmao lmfao btw idk ngl tbh omg wtf bruh bro bros gonna wanna gotta
kinda sorta lemme gimme dunno yall yo yeah yep nope nah ok okay plz pls thx ty np brb afk gg ez pov ikr imo imho fyi asap irl dm dms pfp haha hahaha
hihi héhé hehe oof sus noob pvp npc roblox robux minecraft fortnite discord youtube tiktok insta snap whatsapp twitch github gitlab google android linux
ubuntu debian windows xiaomi samsung iphone ipad claude anthropic brave chrome firefox kornlinux apk pdf html css json lua luau js http https www url usb
hdmi cpu gpu ram ssd hd uhd fps ui ux ai ia api dev devs admin config repo repos git npm sudo apt bash ssh regex async localhost readme todo
cmake gradle kotlin docker nginx vite vue react nextjs tailwind supabase firebase vercel netlify typescript javascript leaderboard login logout""".split()
# Justes, mais jamais proposés à la place d'un autre mot.
RUDE = re.compile("(mother|bull)?(fuck|shit)|cunt|nigg|faggot|bitch|whore|slut|dick(s|head)?$|cock(s)?$|puss(y|ies)$|wank|porn|"
                  "encul|pute(s)?$|putain|salop|connar|connass|bite(s)?$|couille|nique|niqu|pédé|bougnoul|négro|branl|chatte(s)?$")


def fetch(name):
    url, digest = SOURCES[name]
    data = urllib.request.urlopen(url).read()
    if hashlib.sha256(data).hexdigest() != digest:
        sys.exit(f"Somme SHA-256 incorrecte : {name}")
    return data


def deb(name):
    """Le dictionnaire d'un paquet Ubuntu, sans l'installer. Il faut dpkg-deb."""
    with tempfile.NamedTemporaryFile(suffix=".deb") as package:
        package.write(fetch(name)); package.flush()
        data = subprocess.run(["dpkg-deb", "--fsys-tarfile", package.name], check=True, capture_output=True).stdout
    with tarfile.open(fileobj=io.BytesIO(data)) as tar:
        return {w.strip() for w in tar.extractfile(f"./usr/share/dict/{name}").read().decode().splitlines()}


def unpack(data):
    """Le peu de msgpack qu'utilise wordfreq : des listes de textes."""
    at = 0
    def read():
        nonlocal at
        b = data[at]; at += 1
        def number(size):
            nonlocal at
            at += size
            return int.from_bytes(data[at - size:at], "big")
        def text(size):
            nonlocal at
            at += size
            return data[at - size:at].decode()
        if 0x80 <= b <= 0x8f: return {read(): read() for _ in range(b & 15)}
        if 0x90 <= b <= 0x9f: return [read() for _ in range(b & 15)]
        if 0xa0 <= b <= 0xbf: return text(b & 31)
        if b in (0xd9, 0xda, 0xdb): return text(number({0xd9: 1, 0xda: 2, 0xdb: 4}[b]))
        if b in (0xdc, 0xdd): return [read() for _ in range(number(2 if b == 0xdc else 4))]
        if b < 0x80: return b
        raise ValueError(hex(b))
    return read()


def frequencies(wheel, language):
    """Mot → fréquence en centièmes de log10, négative."""
    lists = unpack(gzip.decompress(wheel.read(f"wordfreq/data/large_{language}.msgpack.gz")))
    return {word: -i for i, words in enumerate(lists[1:]) for word in words}


def plain(word):
    word = word.replace("œ", "oe").replace("æ", "ae").replace("'", "").replace("-", "")
    return "".join(c for c in unicodedata.normalize("NFD", word) if not unicodedata.combining(c))


def neighbours(word):
    """Tout ce qui est à une faute de frappe de [word]."""
    abc = LETTERS[:26]
    for i in range(len(word) + 1):
        if i < len(word):
            yield word[:i] + word[i + 1:]
            for c in abc: yield word[:i] + c + word[i + 1:]
        if i + 1 < len(word): yield word[:i] + word[i + 1] + word[i] + word[i + 2:]
        for c in abc: yield word[:i] + c + word[i:]


wheel = zipfile.ZipFile(io.BytesIO(fetch("wordfreq")))
freq = {language: frequencies(wheel, language) for language in ("fr", "en")}
real = {"fr": deb("french") | set(MORE["fr"].split()), "en": deb("american-english") | deb("british-english") | set(MORE["en"].split())}
# Le « 's » de l'anglais est traité par le clavier ; restent les vraies contractions.
CONTRACTIONS = {w for w in freq["en"] if re.fullmatch("[a-z]+n't|[a-z]+'(re|ve|ll|d|m)|(it|that|there|here|what|who|where|how|he|she|let)'s", w) and freq["en"][w] > -600}
real["en"] = {w for w in real["en"] if "'" not in w} | CONTRACTIONS
real["fr"] |= {w for w in freq["fr"] if re.fullmatch("(jusqu|lorsqu|puisqu|quoiqu)'(à|au|aux|en|ici|alors|où|il|ils|elle|elles|on|un|une)", w)}
# wfrench écrit « coeur » : « cœur » s'ajoute quand c'est ainsi qu'on l'écrit.
real["fr"] |= {w for w in freq["fr"] if "œ" in w and w.replace("œ", "oe") in real["fr"]}

words, known = {}, set(CHAT)
# Les noms propres ne sont pas proposés : une faute donnerait un prénom au hasard.
for language in real:
    known |= {w.lower() for w in real[language] if w != w.lower()}
    real[language] = {w for w in real[language] if w == w.lower()}
for i, language in enumerate(("fr", "en")):
    for word in real[language]:
        if not WORD.fullmatch(word): continue
        value = freq[language].get(word)
        # wordfreq coupe les mots composés : leur partie la moins fréquente donne une idée, en plus rare.
        if value is None and "-" in word:
            value = min((freq[language].get(part, -900) for part in word.split("-") if part), default=-900) - 100
        if value is None or value < -750 or RUDE.match(word): known.add(word)
        else: words.setdefault(word, [0, 0])[i] = 255 + round(value / 4)

# Les autres mots courants : des noms, de l'argot… ou des fautes, reconnues à un mot juste bien plus courant tout près.
best = {}
for word, pair in words.items():
    for i in (0, 1):
        if pair[i]: best[plain(word), i] = max(best.get((plain(word), i), -999), (pair[i] - 255) * 4)
marked = {plain(w) for w, pair in words.items() if w != plain(w) and pair[0]}
strict = {word: (max(pair) - 255) * 4 for word, pair in words.items()}
# Assez courant pour être voulu : les sigles et les noms courts ressemblent toujours à autre chose.
COMMON = {2: -999, 3: -590, 4: -575, 5: -550}
for word in freq["fr"].keys() | freq["en"].keys():
    values = [freq[language].get(word, -999) for language in ("fr", "en")]
    value = max(values)
    if value < -660 or word in words or not WORD.fullmatch(word) or len(word) < 2: continue
    # « maitre » et « connait » sont justes depuis 1990.
    if any(right in words for right in (word[:i] + {"i": "î", "u": "û"}[c] + word[i + 1:] for i, c in enumerate(word) if c in "iu")):
        known.add(word); continue
    # Un accent ou une apostrophe oubliés, dans la langue où ce mot est le plus courant. Un accent écrit exprès est gardé s'il n'y a pas mieux.
    if word == plain(word) or plain(word) in marked:
        if best.get((plain(word), 0 if values[0] > values[1] - 30 else 1), -999) > value - 30: continue
    elif value > -620:
        known.add(word); continue
    if value < COMMON.get(len(word), -480) and max((strict.get(near, -999) for near in neighbours(word)), default=-999) > value + 200: continue
    known.add(word)
known -= words.keys()
known = {w for w in known if WORD.fullmatch(w)}

# L'arbre
root = {}
for word, pair in words.items():
    node = root
    for letter in word: node = node.setdefault(letter, {})
    node[""] = pair
level, letters, children, scores = [("a", root)], bytearray(), bytearray(), (bytearray(), bytearray())
while level:
    below = []
    for letter, node in level:
        pair = node.pop("", (0, 0))
        letters.append(LETTERS.index(letter)); children.append(len(node))
        scores[0].append(pair[0]); scores[1].append(pair[1])
        below += sorted(node.items(), key=lambda item: LETTERS.index(item[0]))
    level = below

# Le filtre : environ une erreur sur 300, et une erreur ne fait que laisser une faute en place.
HASHES = 8
bits = len(known) * 12 // 32 * 32 + 32
bloom = bytearray(bits // 8)
for word in known:
    digest = 0xcbf29ce484222325
    for letter in word: digest = (digest ^ LETTERS.index(letter)) * 0x100000001b3 & 0xffffffffffffffff
    digest ^= digest >> 32
    one, two = digest & 0x7fffffff, digest >> 32 | 1
    for i in range(HASHES):
        bit = (one + i * two) % bits
        bloom[bit >> 3] |= 1 << (bit & 7)

with open(OUT, "wb") as out:
    out.write(struct.pack(">4sII", b"KMO1", len(letters), bits))
    for part in (letters, children, *scores, bloom): out.write(part)
print(f"{len(words)} mots, {len(letters)} nœuds, {len(known)} mots à laisser, {os.path.getsize(OUT)} octets")
if len(sys.argv) > 1:   # pour vérifier à la main
    with open(sys.argv[1], "w") as out: out.writelines(f"{w}\n" for w in sorted(known))
