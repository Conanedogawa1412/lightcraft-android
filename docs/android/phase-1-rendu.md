# LightCraft Android — Phase 1 : rendu instantané

## Mesures

Banc : `apps/lightcraft-android/examples/bench_render.rs` (mêmes appels que l'appli : import, ouverture,
rendus brouillon pendant un glissement, rendu plein au relâchement). Fichiers de test 4080 × 3072
(12,5 Mpx, la taille par défaut du Pixel 9 Pro) : un JPEG et un DNG Bayer RGGB (JPEG sans perte).
Vue : 1280 × 1900 px (zone photo d'un Pixel 9 Pro en portrait). Machine : 4 cœurs x86, moteur sur CPU
(pas de GPU matériel ici). Les chiffres du téléphone s'obtiennent avec Préférences › Afficher les
mesures de rendu (voir plus bas).

    cargo run --release -p lightcraft-android --example bench_render -- <dossier avec bench.jpg et bench.ppm>
    LIGHTCRAFT_PROFILE=1 …   # temps de chaque étape du pipeline

### Étapes d'un premier affichage (DNG, CPU)

| Étape | Temps |
|---|---|
| Décodage JPEG sans perte + recherche des pixels chauds | ~190 ms (pixels chauds) + décodage |
| Dématriçage (« develop ») vers 2560 px | 251 ms |
| Récupération des hautes lumières | 70 ms |
| Conversion couleur | 35 ms |
| Mise à l'échelle de la source (« fit ») | 106 ms |
| Échantillonnage à la taille de la vue | 13 ms |
| Balance des blancs + réduction du bruit | 75 ms |
| Préparation (plans locaux) | 11 ms |
| Finition (tons, couleur, sortie sRGB) | 30 ms |
| Histogramme | 0,6 ms |
| Copie des pixels vers l'image Android (2 copies de 4,9 Mo) | < 1 ms |

### Pendant un glissement (ms par mouvement)

| Curseur | Fichier | Brouillon 0,6 (v0.0.6) | Brouillon à budget (v0.0.7+) | Plein au relâchement |
|---|---|---|---|---|
| Exposition | JPEG | 11,5 (87 i/s) | 4,8 (208 i/s) | 66 |
| Clarté | JPEG | 18,7 (54 i/s) | 8,2 (122 i/s) | 100 |
| Temp. | JPEG | 11,7 (86 i/s) | 5,1 (198 i/s) | 73 |
| Exposition | DNG | 11,9 (84 i/s) | 5,0 (201 i/s) | 137 |
| Clarté | DNG | 16,9 (59 i/s) | 7,2 (139 i/s) | 148 |
| Temp. (Kelvin) | DNG | 41,2 (24 i/s) | 20,2 (50 i/s) | 123 |

Une fois une étape en cache, un mouvement ne refait que ce qui en dépend : l'exposition ne refait
que la finition ; la balance des blancs d'un RAW refait aussi la réduction du bruit, d'où son coût.

### Ouverture d'un RAW (avant / après la phase 1)

| | v0.0.8 | v0.0.9 |
|---|---|---|
| Première vue pleine du DNG (à froid, après l'aperçu rapide) | 779 ms | 676 ms |

La recherche des pixels chauds (~190 ms par décodage) était refaite à chaque décodage du même
fichier : pour l'aperçu rapide, pour la vue, et à chaque retour sur la photo. Elle est maintenant
faite une fois par fichier ; les décodages suivants réappliquent les corrections mémorisées.

## Choix de la solution GPU

Le moteur a déjà un pipeline GPU complet (wgpu, Vulkan sur Android, noyaux WGSL), utilisé par
l'appli pour l'aperçu. Il fait ce que demande la phase :

- la source (déjà dématriçée pour un RAW, ~2560 px) est envoyée **une seule fois** sur le GPU et y
  reste (`GpuStages.source`) ;
- chaque étape (échantillonnage à la taille de l'écran, balance des blancs et bruit, plans de
  contraste local…) reste en mémoire GPU, rangée selon les seuls réglages dont elle dépend, pour deux
  tailles à la fois (brouillon et pleine) ; un mouvement de curseur ne relance que les shaders des
  étapes concernées ;
- ce sont **les mêmes formules** que l'export : chaque noyau GPU est le portage d'une étape du
  pipeline CPU de référence, et une suite de tests compare les deux.

J'ai donc écarté un second pipeline en AGSL ou OpenGL ES côté Android : il aurait fallu réécrire
chaque réglage une deuxième fois, et l'aperçu aurait fini par différer de l'export.

### Équivalence CPU / GPU

Suite `crates/gpu/tests/it/equivalence.rs`, lancée sur Vulkan (lavapipe) :
**298 cas comparés, écart maximal 1 niveau sur 255, écart moyen 0,0005** (seuils de la suite :
moyenne < 0,5, maximum ≤ 3). Aucun écart visible. Sur le téléphone, le pilote Mali peut arrondir
différemment ; le moteur retombe sur le CPU si le GPU échoue (indiqué dans les mesures de rendu).

## Ce qui a changé dans cette phase

- **Brouillon adaptatif** : le budget du brouillon part de 0,35 Mpx puis s'ajuste après chaque rendu
  pour tenir ~12 ms (60 images/s avec le temps de dessin), entre 0,12 et 0,7 Mpx : plus net sur un
  téléphone rapide, plus léger sur un lent.
- **Pixels chauds** mémorisés par fichier (moteur, `crates/raw/src/hotpixel.rs`,
  `crates/engine/src/files/load.rs`).
- **Mesures sur le téléphone** : Préférences › Afficher les mesures de rendu. Sur la photo : type et
  taille du dernier rendu, temps du moteur et de la conversion en image, images par seconde pendant
  le geste, budget du brouillon, temps d'ouverture, moteur utilisé (GPU et son nom, ou CPU et la
  raison). Les mêmes lignes vont dans logcat (`LightCraftPerf`).
- Déjà en place depuis la v0.0.7 : envoi au moteur de la seule dernière valeur d'un glissement,
  abandon des brouillons devenus inutiles, réutilisation des images de brouillon.
