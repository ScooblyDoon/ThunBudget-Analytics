# Offline merchant catalogue

## Bundled starter data

The initial `merchant_catalog.json` is a curated alias list shipped in the APK. It includes common federal brands and a starter set of names used in Krasnoyarsk. It canonicalizes names and proposes a broad category; it is not a complete list of branches, addresses, transport services or every business in the region.

Regional names were checked against:
- Official Krasny Yar Group information about Krasny Yar and Baton: https://www.krasyar.ru/about/
- Official Komandor customer information and its store formats: https://sm-komandor.ru/customers/
- NGS24 regional retail overview, including Komandor, Krasny Yar, Baton and Russian Razgulyayka: https://ngs24.ru/text/business/2024/10/06/74177009/
- Official Gubernskie Apteki locations: https://gubernskieapteki.ru/apteki/
- Krasnoyarsk pharmacy network listing including Gubernskie Apteki, Apteka ot sklada, Pion-farma and Zhivika: https://socialnye-apteki.ru/filial/krasnoyarsk/map/5

## OpenStreetMap expansion

The repo includes `tools/build_krasnoyarsk_osm_merchant_catalog.py` to create a compact alias catalogue from an Overpass JSON extract already filtered to Krasnoyarsk Krai relation 190090. The raw regional PBF is not bundled: the Geofabrik Siberian Federal District extract is hundreds of megabytes, while the app only needs normalized names, aliases and category tags.

When OSM-derived data is added, generated output must preserve OpenStreetMap attribution and ODbL share-alike terms:
- https://www.openstreetmap.org/copyright
- https://www.geofabrik.de/data/download.html

The current asset is a maintained seed and is **not** an OSM extract. The importer adds OSM attribution and the ODbL licence metadata only when it processes an actual OSM extract.


## Additional entries in catalogue version 2

The version 2 update adds another small set of aliases. The list is still curated rather than exhaustive, and the sources below validate the presence/category of selected names; they do not prove every branch or every alias.

- Krasnoyarsk regional retail: «Фасоль» and «Красноярскнефтепродукт» were reported as a joint local convenience-store / fuel-station project; «Провинция Солгон» is listed as a local food and meat-products store network. References: https://krasnoyarsk.dk.ru/news/v-krasnoyarsk-zashla-produktovaya-set-magazinov-fasol-237098995 and https://krasnoyarsk.jsprav.ru/magazinyi-produktov/provintsiia-solgon-3/
- Regional store names «Чистые Луга», «Красноярский хлеб» and «БигСи» appear as regional retail chains in a Krasnoyarsk academic/industry market overview. This source is dated and only supports historical regional presence; it is not a guarantee of current branch activity: https://economics.sfu-kras.ru/rrpt/assets/files/%D0%A1%D0%B1%D0%BE%D1%80%D0%BD%D0%B8%D0%BA%20%282016%29.pdf#page=367
- «Green House», «Перчини» and «Хочу Пури» are listed in the current Planeta Mall food directory; the page identifies Green House as a coffee-shop chain from Krasnoyarsk: https://krs.planeta-mall.ru/food/93511
- «Академия кофе», «Traveler's Coffee» and «Green House» are listed among Krasnoyarsk coffee shops in a directory updated in October 2026: https://www.mirstat.ru/krasnoyarsk-krai/coffee_shop.html
- The brand alias «ФАРМЭКОНОМ» is supported by its app/brand presence and a regional pharmacy footprint listing: https://play.google.com/store/apps/details?id=ru.pharmeconom.app

The alias catalogue normalizes punctuation and letter variants, so multiple spellings may intentionally point to the same canonical merchant. It does not store store addresses, transaction IDs or geographic coordinates.
