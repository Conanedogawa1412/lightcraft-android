# Étape C : yeux rouges par IA embarquée

> Depuis la 1.0.2, la détection et la correction suivent la méthode de référence : voir
> [v1.0.2-yeux-rouges.md](v1.0.2-yeux-rouges.md). Le modèle de points du visage ne sert plus qu'à vérifier.

## Modèle

- **MediaPipe Face Landmarker** (détecteur BlazeFace « short range » + 478 points avec l'iris), licence
  Apache-2.0 (`crates/faces/models/mediapipe/LICENSE`, provenance et empreintes dans le `README.md` voisin).
- Converti de TFLite en ONNX par `tools/mediapipe/tfl2onnx.py` (poids en float16) ; écart avec LiteRT :
  6e-4 (détecteur) et 2e-4 (points).
- Les deux fichiers sont inclus dans la bibliothèque native (`include_bytes!`) : **jamais téléchargés**.
  Taille ajoutée : 2,74 Mo (290 Ko pour le détecteur, 2,45 Mo pour les points).

## Puce utilisée

| Ordre | Puce | Pourquoi |
|---|---|---|
| 1 | GPU (Vulkan via wgpu, interpréteur ONNX du moteur) | le résultat est d'abord vérifié contre le CPU (tolérance 2e-3) ; il n'est gardé que s'il est plus rapide |
| 2 | CPU multi-cœur | repli si le GPU est absent, différent ou plus lent |
| — | NPU/TPU du Tensor | non utilisé : NNAPI est obsolète depuis Android 15 et l'accès au TPU demande le Tensor SDK (bêta) ou les services Google Play, tous deux exclus |

Aucune bibliothèque ajoutée (pas de LiteRT ni d'ONNX Runtime) : le moteur exécutait déjà ses réseaux ONNX.
La puce réellement choisie apparaît dans Préférences › Mesures de rendu (ligne « IA »).

## Correction

1. Détection des visages sur l'image entière et sur 9 tuiles (petits visages), puis points du visage en deux
   passes, avec la rotation alignée sur les yeux.
2. Les 5 points de chaque iris donnent son centre et son rayon ; seule la zone dans le cercle de l'iris (hors
   paupières) est examinée.
3. Rougeur = (R − max(V, B)) / R (si R ≥ 70) ; seuil adaptatif d'Otsu borné à [0,5 ; 0,75] ; fermeture
   morphologique, plus grande composante centrée, trous bouchés, contour (24 rayons) par enveloppe convexe.
4. Seul ce **contour de pupille** est enregistré dans la pile de retouches (`RedEye.pupil`).
5. Rendu (CPU et GPU, même formule) : rouge ramené au niveau de (V+B)/2, luminosité gardée, pupille
   assombrie selon l'intensité, reflet blanc du flash conservé, bord progressif de 1,5 px.

Modes : **Auto** (tous les yeux en un geste), **toucher** (un œil, relance la détection sur cet œil, curseur
d'intensité), **repli sans visage** (tache rouge la plus ronde autour du toucher), **animaux** (reflet vert,
jaune ou blanc trouvé autour du toucher).

## Mesures (CPU de la machine de compilation, x86, sans GPU)

| Étape | Temps |
|---|---|
| Image de travail (3072 px, premier appel seulement) | 350 à 450 ms |
| Détecteur (10 passes) | ≈ 47 ms |
| Points d'un visage (2 passes) | 33 à 37 ms |

Sur le Pixel 9 Pro, les temps réels s'affichent après « Auto » et dans les mesures de rendu.

## Essais

10 portraits de test (peaux claires et foncées, yeux clairs et foncés, petites et grandes pupilles, une à trois
personnes) avec des yeux rouges ajoutés : tous corrigés ; aucun faux positif sur les photos sans yeux rouges ;
deux corrections légères sur des yeux naturellement rougeâtres. Les images de test ne sont pas dans le dépôt
(droits incertains).

## Vie privée

- Points du visage et des yeux : en mémoire uniquement ; jamais écrits dans un fichier, un cache sur disque, le
  journal (aucun appel de journalisation dans ce code) ni dans les métadonnées. Depuis la 1.0.1, les visages de
  la photo ouverte sont cherchés une fois, en arrière-plan dès son affichage, et gardés en mémoire pour cette
  photo seulement (remplacés à la photo suivante) ; les pixels de la dernière image de travail aussi.
- Le XMP exporté ne contient que les métadonnées de la photo (`write_xmp(meta, None)`), jamais les réglages.
- Manifest fusionné : aucune autorisation réseau ; le receiver ajouté par AndroidX (`ProfileInstallReceiver`) est
  retiré. Composants restants : l'activité, le `FileProvider` de l'appli (appareil photo) et
  `InitializationProvider` d'AndroidX (non exporté, initialisation locale au démarrage).
- Autorisations de l'APK : `READ_MEDIA_IMAGES`, `READ_MEDIA_VISUAL_USER_SELECTED`, `READ_EXTERNAL_STORAGE`
  (jusqu'à Android 12), `…DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` (propre à l'appli, ajoutée par AndroidX,
  sans lien avec le réseau).
