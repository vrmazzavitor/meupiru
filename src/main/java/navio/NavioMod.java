package navio;

import java.util.*;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

public class NavioMod implements ModInitializer {
    static final int MAX = 4096;             // tamanho máximo do navio
    static final int RAPIDO = 8, LENTO = 40; // ticks por bloco
    // 2 = avisa cliente, 16 = sem atualizar vizinhos, 32 = sem drops, 256 = baú não derrama
    static final int FLAGS = 2 | 16 | 32 | 256;
    static final String[] NIVEIS = {"recolhida", "1/3 aberta", "2/3 aberta", "toda aberta"};

    static final Set<Block> TERRENO = Set.of(Blocks.STONE, Blocks.DEEPSLATE, Blocks.DIRT,
            Blocks.GRASS_BLOCK, Blocks.SAND, Blocks.SANDSTONE, Blocks.GRAVEL, Blocks.CLAY,
            Blocks.BEDROCK);
    static final Set<Block> PLANTAS = Set.of(Blocks.SEAGRASS, Blocks.TALL_SEAGRASS,
            Blocks.KELP, Blocks.KELP_PLANT);

    static class Navio {
        ServerLevel level;
        Set<BlockPos> blocos;
        BlockPos leme;
        Direction rumo;
        int linhaDagua, espera;
        List<Vela> velas = new ArrayList<>();
        Map<BlockPos, BlockState> guardada = new HashMap<>(); // lã recolhida
    }

    static class Vela {
        Set<BlockPos> todos = new HashSet<>(), pano = new HashSet<>();
        int nivel = 3;
    }

    final List<Navio> navios = new ArrayList<>();

    @Override
    public void onInitialize() {
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (hand != InteractionHand.MAIN_HAND || !player.getMainHandItem().isEmpty()
                    || !(world instanceof ServerLevel level) || !(player instanceof ServerPlayer sp))
                return InteractionResult.PASS;
            BlockPos alvo = hit.getBlockPos();
            for (Navio n : navios) {
                if (n.level != level || !n.blocos.contains(alvo)) continue;
                if (alvo.equals(n.leme)) {
                    if (player.isShiftKeyDown()) {
                        n.velas.forEach(v -> ajustar(n, v, 3));
                        navios.remove(n);
                        aviso(sp, "Navio liberado para obras");
                    } else aviso(sp, virar(n, sp.getDirection()));
                    return InteractionResult.SUCCESS;
                }
                Vela escolhida = null;
                if (level.getBlockState(alvo).is(Blocks.TRIPWIRE_HOOK)) {
                    // a cordinha comanda a vela mais próxima na horizontal
                    escolhida = n.velas.stream().min(Comparator.comparingInt(
                            (Vela v) -> distancia(v, alvo))).orElse(null);
                } else {
                    for (Vela v : n.velas) if (v.todos.contains(alvo)) escolhida = v;
                }
                if (escolhida == null) return InteractionResult.PASS;
                ajustar(n, escolhida, (escolhida.nivel + 1) % 4);
                aviso(sp, "Vela " + NIVEIS[escolhida.nivel]);
                return InteractionResult.SUCCESS;
            }
            if (!level.getBlockState(alvo).is(Blocks.LODESTONE)) return InteractionResult.PASS;
            aviso(sp, montar(level, alvo, sp.getDirection()));
            return InteractionResult.SUCCESS;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            for (Navio n : navios) {
                int total = 0, abertos = 0;
                for (Vela v : n.velas) {
                    total += v.pano.size();
                    for (BlockPos p : v.pano) if (!n.guardada.containsKey(p)) abertos++;
                }
                if (abertos == 0) { n.espera = 0; continue; }
                if (++n.espera < LENTO - (LENTO - RAPIDO) * abertos / total) continue;
                n.espera = 0;
                BlockPos passo = BlockPos.ZERO.relative(n.rumo);
                if (!transformar(n, p -> p.offset(passo), Rotation.NONE))
                    n.velas.forEach(v -> ajustar(n, v, 0)); // encalhou: para
            }
        });
        // devolve toda a lã antes do mundo ser salvo
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            navios.forEach(n -> n.velas.forEach(v -> ajustar(n, v, 3)));
            navios.clear();
        });
    }

    static void aviso(ServerPlayer p, String texto) {
        p.sendOverlayMessage(Component.literal(texto));
    }

    static int distancia(Vela v, BlockPos corda) {
        return v.todos.stream().mapToInt(p -> Math.abs(p.getX() - corda.getX())
                + Math.abs(p.getZ() - corda.getZ())).min().orElse(Integer.MAX_VALUE);
    }

    // Mostra as fileiras de cima para baixo conforme o nível
    static void ajustar(Navio n, Vela v, int nivel) {
        int topo = v.todos.stream().mapToInt(BlockPos::getY).max().getAsInt();
        int base = v.todos.stream().mapToInt(BlockPos::getY).min().getAsInt();
        int visiveis = ((topo - base) * nivel + 2) / 3;
        for (BlockPos p : v.pano) {
            BlockState s = n.level.getBlockState(p);
            if (topo - p.getY() <= visiveis) {
                if (s.isAir() && n.guardada.containsKey(p))
                    n.level.setBlock(p, n.guardada.remove(p), FLAGS);
            } else if (s.is(BlockTags.WOOL)) {
                n.guardada.put(p, s);
                n.level.setBlock(p, Blocks.AIR.defaultBlockState(), FLAGS);
            }
        }
        v.nivel = nivel;
    }

    // Vela = parede de lã (1 bloco de espessura, 2+ de altura). A fileira do topo é a verga.
    static void acharVelas(Navio n) {
        Set<BlockPos> visto = new HashSet<>();
        for (BlockPos ini : n.blocos) {
            if (visto.contains(ini) || !n.level.getBlockState(ini).is(BlockTags.WOOL)) continue;
            Vela v = new Vela();
            Deque<BlockPos> fila = new ArrayDeque<>(List.of(ini));
            while (!fila.isEmpty()) {
                BlockPos p = fila.poll();
                if (!n.blocos.contains(p) || !n.level.getBlockState(p).is(BlockTags.WOOL)
                        || !visto.add(p)) continue;
                v.todos.add(p);
                for (Direction d : Direction.values()) fila.add(p.relative(d));
            }
            int topo = v.todos.stream().mapToInt(BlockPos::getY).max().getAsInt();
            boolean fina = v.todos.stream().map(BlockPos::getX).distinct().count() == 1
                    || v.todos.stream().map(BlockPos::getZ).distinct().count() == 1;
            for (BlockPos p : v.todos) if (p.getY() < topo) v.pano.add(p);
            if (fina && !v.pano.isEmpty()) n.velas.add(v);
        }
    }

    static boolean agua(BlockState s) {
        return s.is(Blocks.WATER) || PLANTAS.contains(s.getBlock());
    }

    // {minX, maxX, minZ, maxZ, minY}
    static int[] limites(Set<BlockPos> blocos) {
        int[] c = {Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE,
                Integer.MAX_VALUE};
        for (BlockPos p : blocos) {
            c[0] = Math.min(c[0], p.getX()); c[1] = Math.max(c[1], p.getX());
            c[2] = Math.min(c[2], p.getZ()); c[3] = Math.max(c[3], p.getZ());
            c[4] = Math.min(c[4], p.getY());
        }
        return c;
    }

    String montar(ServerLevel level, BlockPos leme, Direction olhar) {
        Set<BlockPos> blocos = new HashSet<>();
        Deque<BlockPos> fila = new ArrayDeque<>();
        blocos.add(leme.immutable());
        fila.add(leme.immutable());
        int linha = Integer.MIN_VALUE;
        while (!fila.isEmpty()) {
            BlockPos p = fila.poll();
            for (Direction d : Direction.Plane.HORIZONTAL)
                if (agua(level.getBlockState(p.relative(d)))) linha = Math.max(linha, p.getY());
            for (BlockPos q : BlockPos.betweenClosed(p.offset(-1, -1, -1), p.offset(1, 1, 1))) {
                BlockState s = level.getBlockState(q);
                if (s.isAir() || agua(s) || TERRENO.contains(s.getBlock()) || blocos.contains(q))
                    continue;
                BlockPos fixo = q.immutable();
                blocos.add(fixo);
                fila.add(fixo);
                if (blocos.size() > MAX) return "Grande demais (ou encostado num cais)";
            }
        }
        if (linha == Integer.MIN_VALUE) return "O navio não está na água";
        incluirPorao(level, blocos, linha);

        Navio n = new Navio();
        n.level = level;
        n.blocos = blocos;
        n.leme = leme.immutable();
        n.linhaDagua = linha;
        // proa: o lado comprido do casco, no sentido mais próximo do olhar
        int[] c = limites(blocos);
        int dx = c[1] - c[0], dz = c[3] - c[2];
        n.rumo = olhar;
        if (dx > dz && olhar.getStepX() == 0) n.rumo = Direction.EAST;
        if (dz > dx && olhar.getStepZ() == 0) n.rumo = Direction.SOUTH;
        acharVelas(n);
        n.velas.forEach(v -> ajustar(n, v, 0));
        navios.add(n);
        return n.velas.isEmpty() ? "Navio montado, mas sem velas"
                : "Navio montado! Puxe a cordinha. Proa: " + n.rumo.getName();
    }

    // Ar fechado dentro do casco abaixo da linha d'água viaja junto (senão alaga)
    void incluirPorao(ServerLevel level, Set<BlockPos> blocos, int linha) {
        int[] c = limites(blocos);
        int x0 = c[0], x1 = c[1], z0 = c[2], z1 = c[3];
        for (int y = c[4]; y <= linha; y++) {
            Set<BlockPos> fora = new HashSet<>();
            Deque<BlockPos> fila = new ArrayDeque<>();
            fila.add(new BlockPos(x0 - 1, y, z0 - 1));
            while (!fila.isEmpty()) {
                BlockPos p = fila.poll();
                if (p.getX() < x0 - 1 || p.getX() > x1 + 1 || p.getZ() < z0 - 1
                        || p.getZ() > z1 + 1 || blocos.contains(p) || !fora.add(p)) continue;
                for (Direction d : Direction.Plane.HORIZONTAL) fila.add(p.relative(d));
            }
            for (int x = x0; x <= x1; x++)
                for (int z = z0; z <= z1; z++) {
                    BlockPos p = new BlockPos(x, y, z);
                    if (!fora.contains(p) && level.getBlockState(p).isAir()) blocos.add(p);
                }
        }
    }

    // Gira o navio em torno do leme para o rumo pedido
    String virar(Navio n, Direction novo) {
        if (novo == n.rumo) return "Já estamos nesse rumo";
        Rotation r = novo == n.rumo.getClockWise() ? Rotation.CLOCKWISE_90
                : novo == n.rumo.getOpposite() ? Rotation.CLOCKWISE_180
                : Rotation.COUNTERCLOCKWISE_90;
        BlockPos l = n.leme;
        if (!transformar(n, p -> p.subtract(l).rotate(r).offset(l), r))
            return "Sem espaço para virar";
        n.rumo = novo;
        return "Novo rumo: " + novo.getName();
    }

    boolean transformar(Navio n, UnaryOperator<BlockPos> f, Rotation rot) {
        ServerLevel level = n.level;
        if (!level.getBlockState(n.leme).is(Blocks.LODESTONE)) return false;
        Set<BlockPos> novos = new HashSet<>();
        for (BlockPos p : n.blocos) {
            BlockPos q = f.apply(p).immutable();
            if (!level.isLoaded(q)) return false;
            if (!n.blocos.contains(q)) {
                BlockState s = level.getBlockState(q);
                if (q.getY() <= n.linhaDagua ? !agua(s) : !s.isAir()) return false;
            }
            novos.add(q);
        }

        Map<BlockPos, BlockState> copia = new HashMap<>();
        Map<BlockPos, CompoundTag> dados = new HashMap<>(); // baús, fornalhas, placas...
        AABB caixa = new AABB(n.leme);
        for (BlockPos p : n.blocos) {
            copia.put(p, level.getBlockState(p));
            BlockEntity be = level.getBlockEntity(p);
            if (be != null) dados.put(p, be.saveWithFullMetadata(level.registryAccess()));
            caixa = caixa.minmax(new AABB(p));
        }
        List<Entity> passageiros = level.getEntities((Entity) null, caixa.inflate(0, 3, 0)).stream()
                .filter(e -> !e.isPassenger())
                .filter(e -> n.blocos.contains(e.blockPosition())
                        || n.blocos.contains(e.blockPosition().below())
                        || n.blocos.contains(e.blockPosition().below(2)))
                .toList();

        dados.keySet().forEach(level::removeBlockEntity);
        for (BlockPos p : n.blocos)
            if (!novos.contains(p))
                level.setBlock(p, p.getY() <= n.linhaDagua
                        ? Blocks.WATER.defaultBlockState() : Blocks.AIR.defaultBlockState(), FLAGS);
        copia.forEach((p, s) -> level.setBlock(f.apply(p), s.rotate(rot), FLAGS));
        dados.forEach((p, tag) -> {
            BlockPos q = f.apply(p).immutable();
            BlockEntity be = BlockEntity.loadStatic(q, level.getBlockState(q), tag,
                    level.registryAccess());
            if (be != null) level.setBlockEntity(be);
        });

        double cx = n.leme.getX() + 0.5, cz = n.leme.getZ() + 0.5;
        BlockPos novoLeme = f.apply(n.leme).immutable();
        for (Entity e : passageiros) {
            double x = e.getX() - cx, z = e.getZ() - cz, rx = x, rz = z;
            if (rot == Rotation.CLOCKWISE_90) { rx = -z; rz = x; }
            if (rot == Rotation.CLOCKWISE_180) { rx = -x; rz = -z; }
            if (rot == Rotation.COUNTERCLOCKWISE_90) { rx = z; rz = -x; }
            e.teleportTo(novoLeme.getX() + 0.5 + rx, e.getY(), novoLeme.getZ() + 0.5 + rz);
        }

        for (Vela v : n.velas) {
            v.todos = v.todos.stream().map(p -> f.apply(p).immutable()).collect(Collectors.toSet());
            v.pano = v.pano.stream().map(p -> f.apply(p).immutable()).collect(Collectors.toSet());
        }
        Map<BlockPos, BlockState> la = new HashMap<>();
        n.guardada.forEach((p, s) -> la.put(f.apply(p).immutable(), s.rotate(rot)));
        n.guardada = la;
        n.blocos = novos;
        n.leme = novoLeme;
        return true;
    }
}
