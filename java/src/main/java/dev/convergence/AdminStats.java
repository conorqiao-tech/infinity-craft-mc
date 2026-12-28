package dev.convergence;

import net.minecraft.commands.arguments.DoubleArgument;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.convergence.mixin.AttributeMapAccess;
import java.util.*;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.attributes.RangedAttribute;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

/** OP4 edits use native state and per-instance extended combat attributes. */
public final class AdminStats {
    static final String STORAGE="admin_stats";
    public record Stat(String id,String label,Item icon,double minimum,double maximum,double step,boolean integer,boolean attribute) {}
    public record Value(double base,double effective,boolean edited) {}
    public record Result(boolean success,String message) {}
    public record Adjustment(String id,double before,double after) {}
    /** Display-only result of clampVitals; never applied as its own admin edit. */
    public record Clamp(String id,double before,double after,double capacity) {
        public boolean changed() {return Double.compare(before,after)!=0;}
    }
    public static final int MAX_XP_LEVEL=maximumXpLevel();
    // Client physics/interaction protocols use these native bounds. Extending them
    // only on the server desynchronizes clients and can make collision queries enormous.
    private static final Set<String> PHYSICS = Set.of("scale", "movement_speed", "flying_speed", "gravity", "jump_strength",
        "step_height", "block_interaction_range", "entity_interaction_range", "movement_efficiency", "water_movement_efficiency", "sneaking_speed", "camera_distance", "luck", "follow_range");
    public static boolean expanded(Stat stat) { return stat.attribute() && !PHYSICS.contains(stat.id()); }
    public static String boundsHint(Stat stat) {
        return stat.id().equals("attack_knockback") ? "Your saved value is preserved. Physical knockback is bounded to keep collision checks responsive."
            : capacityId(stat.id())!=null ? "Enter the amount directly. Any needed capacity increase is included in the confirmation. 2 points = 1 heart. Damage still consumes hearts."
            : expanded(stat) ? "Normal attribute cap removed. The menu's number is authoritative; client bars may stop growing."
            : stat.attribute() ? "Minecraft movement, size and interaction limits apply on unmodified clients."
            : stat.id().equals("xp_level") ? "XP must fit Minecraft's total experience integer."
            : "Current values continue to change during gameplay.";
    }
    private static Consumer<ServerPlayer> menuOpener;
    private AdminStats() {}

    public static void setMenuOpener(Consumer<ServerPlayer> opener) {menuOpener=opener;}
    static Holder.Reference<Attribute> attribute(String id) {
        var key=Identifier.tryParse(id);
        return key==null?null:BuiltInRegistries.ATTRIBUTE.get(key).orElse(null);
    }
    private static String id(Holder<Attribute> entry) {
        var key=BuiltInRegistries.ATTRIBUTE.getKey(entry.value());
        return key.getNamespace().equals("minecraft")?key.getPath():key.toString();
    }
    private static String key(Holder<Attribute> entry) {return BuiltInRegistries.ATTRIBUTE.getKey(entry.value()).toString();}
    /** A preview must not materialize default instances in native saved attributes. */
    static AttributeInstance cachedAttribute(LivingEntity target,Holder<Attribute> entry) {
        return ((AttributeMapAccess)target.getAttributes()).infinity$getInstances().get(entry);
    }
    static AttributeInstance detachedAttribute(LivingEntity target,Holder<Attribute> entry) {
        var map=(AttributeMapAccess)target.getAttributes();
        var current=map.infinity$getInstances().get(entry);
        if(current==null)return map.infinity$getSupplier().createInstance(ignored->{},entry);
        var copy=new AttributeInstance(entry,ignored->{});copy.replaceFrom(current);return copy;
    }
    private static CompoundTag originals(LivingEntity target) {
        return target instanceof ServerPlayer player?GameModes.state(player).getCompoundOrEmpty(STORAGE):
            target instanceof AdminStatEntity saved?saved.infinity$adminStats():new CompoundTag();
    }
    private static void writeOriginals(LivingEntity target,CompoundTag records) {
        if(target instanceof ServerPlayer player) {
            if(records.isEmpty())GameModes.state(player).remove(STORAGE);else GameModes.state(player).put(STORAGE,records);
        } else if(target instanceof AdminStatEntity saved)saved.infinity$adminStats(records);
    }
    public static boolean helper(LivingEntity target) {
        if(!(target instanceof IronGolem)||!(target.level() instanceof ServerLevel world)||target.isRemoved())return false;
        var agents=AgentCompanions.get(world.getServer());
        return agents.loaded.get(target.getUUID())==target&&agents.data.agents.containsKey(target.getStringUUID());
    }
    public static String displayName(LivingEntity target) {
        if(helper(target))return "AI " + AgentCompanions.get(((ServerLevel)target.level()).getServer()).data.agents.get(target.getStringUUID()).name();
        return target.getName().getString();
    }
    public static List<Stat> list(LivingEntity target) {
        var result=new ArrayList<Stat>();
        result.add(new Stat("health","Current health",Items.DYE.red(),0,target.getMaxHealth(),1,false,false));
        if(target instanceof ServerPlayer player) {
        result.add(new Stat("food","Food",Items.COOKED_BEEF,0,Integer.MAX_VALUE,1,true,false));
        result.add(new Stat("saturation","Saturation",Items.GOLDEN_CARROT,0,Float.MAX_VALUE,1,false,false));
        result.add(new Stat("exhaustion","Exhaustion",Items.ROTTEN_FLESH,0,Float.MAX_VALUE,1,false,false));
        result.add(new Stat("xp_level","XP level",Items.EXPERIENCE_BOTTLE,0,MAX_XP_LEVEL,1,true,false));
        }
        result.add(new Stat("absorption","Absorption hearts",Items.GOLDEN_APPLE,0,target.getMaxAbsorption(),1,false,false));
        BuiltInRegistries.ATTRIBUTE.stream().map(BuiltInRegistries.ATTRIBUTE::wrapAsHolder)
            .filter(entry->target.getAttributes().hasAttribute(entry)).sorted(Comparator.comparing(AdminStats::id)).forEach(entry->{
                var attr=entry.value();String name=id(entry);
                double min=attr instanceof RangedAttribute range?range.getMinValue():-Double.MAX_VALUE;
                double max=attr instanceof RangedAttribute range?range.getMaxValue():Double.MAX_VALUE;
                if(!PHYSICS.contains(name))max=Float.MAX_VALUE;
                double step=name.contains("speed")||name.contains("gravity")||name.contains("resistance")?.01:name.equals("scale")?.1:1;
                Item icon=name.contains("health")?Items.APPLE:name.contains("attack")?Items.IRON_SWORD:
                    name.contains("armor")?Items.IRON_CHESTPLATE:name.contains("speed")?Items.FEATHER:Items.REDSTONE;
                var stat=new Stat(name,name.equals("max_health")?"Health capacity (max health)":name.equals("max_absorption")?"Absorption capacity":Component.translatable(attr.getDescriptionId()).getString(),icon,min,max,step,false,true);
                if(name.equals("max_health"))result.add(1,stat);else result.add(stat);
            });
        return List.copyOf(result);
    }
    public static Stat find(LivingEntity target,String id) {
        String normalized=id.startsWith("minecraft:")?id.substring(10):id;
        return list(target).stream().filter(stat->stat.id().equals(normalized)).findFirst().orElse(null);
    }
    public static Value value(LivingEntity target,Stat stat) {
        double value;
        if(stat.attribute()) {
            var entry=attribute(stat.id());
            if(entry==null||!target.getAttributes().hasAttribute(entry))return new Value(Double.NaN,Double.NaN,false);
            return new Value(target.getAttributes().getBaseValue(entry),target.getAttributes().getValue(entry),originals(target).contains(key(entry)));
        }
        if(stat.id().equals("health"))value=target.getHealth();
        else if(stat.id().equals("absorption"))value=target.getAbsorptionAmount();
        else if(target instanceof ServerPlayer player)value=switch(stat.id()) {
            case "food"->player.getFoodData().getFoodLevel();
            case "saturation"->player.getFoodData().getSaturationLevel();
            case "exhaustion"->hungerData(player).getFloatOr("foodExhaustionLevel",0);
            case "xp_level"->player.experienceLevel;default->Double.NaN;
        };
        else value=Double.NaN;
        return new Value(value,value,false);
    }
    public static double original(LivingEntity target,Stat stat) {
        var entry=stat.attribute()?attribute(stat.id()):null;
        return entry==null?Double.NaN:originals(target).getCompoundOrEmpty(key(entry)).getDoubleOr("original",Double.NaN);
    }
    /** The movement base shares vanilla abilities' float precision; menus preview that exact value. */
    public static double normalizedValue(Stat stat,double amount) {
        return stat.attribute()?stat.id().equals("movement_speed")?(double)(float)amount:amount:
            stat.integer()?amount:(double)(float)amount;
    }
    public static String capacityId(String id) {
        return switch(id) {case "health"->"max_health";case "absorption"->"max_absorption";default->null;};
    }
    /** Direct vital entry can grow its capacity; no separate capacity edit is required. */
    public static double inputMaximum(Stat stat) {return capacityId(stat.id())!=null?Float.MAX_VALUE:stat.maximum();}
    public static List<Adjustment> planSet(LivingEntity target,String id,double amount) {
        var stat=find(target,id);
        if(stat==null)throw new IllegalArgumentException("Unknown or unsupported stat: "+id);
        if(!Double.isFinite(amount)||amount<stat.minimum()||amount>inputMaximum(stat)||stat.integer()&&amount!=Math.rint(amount))
            throw new IllegalArgumentException("Use "+(stat.integer()?"a whole number":"a finite number")+" from "+stat.minimum()+" to "+inputMaximum(stat)+" for "+stat.label()+".");
        amount=normalizedValue(stat,amount);
        var changes=new ArrayList<Adjustment>();
        String capacity=capacityId(stat.id());
        if(capacity!=null && amount>stat.maximum()) {
            var limit=find(target,capacity);
            if(limit==null)throw new IllegalArgumentException("This target has no editable capacity for "+stat.label()+".");
            var current=detachedAttribute(target,attribute(capacity));
            // Evaluate a detached copy so equipment/effect modifiers are preserved and
            // a draft never changes the real entity, even with a negative multiplier.
            var probe=new AttributeInstance(attribute(capacity),ignored->{});
            probe.replaceFrom(current);((AdminAttribute)probe).infinity$expanded(true);
            double base=Math.max(current.getBaseValue(),amount);
            probe.setBaseValue(base);
            if((float)probe.getValue()<amount) {
                double low=base,high=limit.maximum();probe.setBaseValue(high);
                if((float)probe.getValue()<amount)throw new IllegalArgumentException("Equipment or effects prevent this capacity. Nothing changed.");
                for(int i=0;i<128;i++) {
                    double mid=low+(high-low)/2;probe.setBaseValue(mid);
                    if((float)probe.getValue()>=amount)high=mid;else low=mid;
                }
                base=high;
            }
            changes.add(new Adjustment(capacity,current.getBaseValue(),base));
        }
        changes.add(new Adjustment(stat.id(),value(target,stat).base(),amount));
        return List.copyOf(changes);
    }
    /** One attribute base write followed by clampVitals, as performed by set or restore. */
    private record Step(String id,double base,boolean expanded) {}
    /** Current vitals that set's clampVitals would lower, or whose capacity the plan lowers. */
    public static List<Clamp> clamps(LivingEntity target,List<Adjustment> plan) {
        var steps=new ArrayList<Step>();
        for(var change:plan) {
            var stat=find(target,change.id());
            if(stat!=null&&stat.attribute())steps.add(new Step(stat.id(),change.after(),expanded(stat)));
        }
        // A direct vital amount is applied after the clamp and replaces it.
        return plan.isEmpty()?List.of():simulate(target,steps,plan.getLast().id());
    }
    /** The same for restore/resetAll: listed order, expansion cleared, saved original (or default) base. */
    public static List<Clamp> resetClamps(LivingEntity target,List<String> ids) {
        var steps=new ArrayList<Step>();
        for(var id:ids) {
            var entry=attribute(id);
            if(entry!=null)steps.add(new Step(id,originals(target).getCompoundOrEmpty(key(entry)).getDoubleOr("original",entry.value().getDefaultValue()),false));
        }
        return simulate(target,steps,null);
    }
    /** Evaluated on detached copies with the same flags and float conversion; never touches the target. */
    private static List<Clamp> simulate(LivingEntity target,List<Step> steps,String direct) {
        if(steps.isEmpty())return List.of(); // Only attribute writes run clampVitals.
        var result=new ArrayList<Clamp>();
        for(var vital:List.of("health","absorption")) {
            if(vital.equals(direct))continue;
            String capacity=capacityId(vital);var entry=attribute(capacity);
            if(entry==null||!target.getAttributes().hasAttribute(entry))continue;
            var probe=detachedAttribute(target,entry);
            float now=(float)probe.getValue(),limit=now;
            float before=vital.equals("health")?target.getHealth():target.getAbsorptionAmount(),after=before;
            for(var step:steps) {
                if(step.id().equals(capacity)) {
                    ((AdminAttribute)probe).infinity$expanded(step.expanded());probe.setBaseValue(step.base());limit=(float)probe.getValue();
                }
                after=Math.max(0,Math.min(after,limit));
            }
            if(after!=before||limit<now)result.add(new Clamp(vital,before,after,limit));
        }
        return List.copyOf(result);
    }
    private static boolean online(ServerPlayer player) {
        return player!=null&&player.connection!=null&&player.connection.player==player&&!player.hasDisconnected()
            &&!player.isRemoved()&&player.level().getServer().getPlayerList().getPlayer(player.getUUID())==player;
    }
    static boolean allowedSource(CommandSourceStack source) {
        if(!Memberships.owner(source))return false;
        if(source.getEntity()==null)return true; // Server console and trusted server command sources.
        return source.getEntity() instanceof ServerPlayer player&&online(player)&&Memberships.operator(player)
            &&player.level().getServer()==source.getServer();
    }
    private static boolean transitioning(ServerPlayer player) {
        var uuid=player.getUUID();
        return GameModes.TRANSITIONS.contains(uuid)||GameModes.PENDING.containsKey(uuid)||GameModes.OPERATOR_TRANSFERS.containsKey(uuid);
    }
    /** Null means this exact source and live target may be edited now. */
    public static String accessError(CommandSourceStack source,LivingEntity target) {
        if(!allowedSource(source))return "Only an online OP level 4 admin or the server console can edit stats.";
        if(target==null||!(target.level() instanceof ServerLevel world)||world.getServer()!=source.getServer()
            ||(target instanceof ServerPlayer player?!online(player):!helper(target)))return "That player session or AI helper is no longer available. Select a live player or registered loaded helper.";
        if(!target.isAlive())return "That target is dead. Select a living player or AI helper.";
        if(target instanceof ServerPlayer player&&transitioning(player))return "Finish the target player's mode change before editing stats.";
        if(source.getEntity() instanceof ServerPlayer actor&&(!actor.isAlive()||transitioning(actor)))
            return "Finish respawning or changing mode before editing stats.";
        return null;
    }
    public static Result set(CommandSourceStack actor,LivingEntity target,String id,double amount) {
        String error=accessError(actor,target);if(error!=null)return new Result(false,error);
        var stat=find(target,id);if(stat==null)return new Result(false,"Unknown or unsupported stat: "+id);
        List<Adjustment> plan;
        try {plan=planSet(target,id,amount);}catch(IllegalArgumentException invalid){return new Result(false,invalid.getMessage());}
        if(plan.size()>1) {
            var capacity=plan.getFirst();var result=set(actor,target,capacity.id(),capacity.after());
            if(!result.success())return result;
        }
        amount=plan.getLast().after();
        if(stat.attribute()) {
            var entry=attribute(stat.id());var instance=target.getAttribute(entry);var records=originals(target);
            if(!records.contains(key(entry))) {
                var record=new CompoundTag();record.putDouble("original",instance.getBaseValue());
                if(entry.equals(Attributes.MOVEMENT_SPEED)&&target instanceof ServerPlayer player)record.putFloat("original_walk_speed",player.getAbilities().getWalkingSpeed());
                records.put(key(entry),record);
            }
            records.getCompoundOrEmpty(key(entry)).putBoolean("expanded",expanded(stat));
            writeOriginals(target,records);
            ((AdminAttribute)instance).infinity$expanded(expanded(stat));
            // Vanilla loads movement speed from abilities, whose storage is a float.
            if(entry.equals(Attributes.MOVEMENT_SPEED)&&target instanceof ServerPlayer player) {player.getAbilities().setWalkingSpeed((float)amount);player.onUpdateAbilities();}
            instance.setBaseValue(amount);clampVitals(target);
        } else {
            if(stat.id().equals("health")) {
                target.setHealth((float)Math.min(amount,target.getMaxHealth()));
                if(amount==0)target.die(target.damageSources().genericKill());
            } else if(stat.id().equals("absorption"))target.setAbsorptionAmount((float)amount);
            else if(target instanceof ServerPlayer player) {
                var hunger=player.getFoodData();
                switch(stat.id()) {
                    case "food"->{hunger.setFoodLevel((int)amount);hunger.setSaturation(Math.min(hunger.getSaturationLevel(),(float)amount));}
                    case "saturation"->hunger.setSaturation((float)amount);
                    case "exhaustion"->{var data=hungerData(player);data.putFloat("foodExhaustionLevel",(float)amount);hunger.readAdditionalSaveData(TagValueInput.create(ProblemReporter.DISCARDING,player.registryAccess(),data));}
                    case "xp_level"->{player.setExperienceLevels((int)amount);player.setExperiencePoints(0);player.totalExperience=(int)xpAtLevel((int)amount);}
                }
            }
            if(target instanceof ServerPlayer player)player.resetSentInfo();
        }
        audit(actor,target,"set",stat.id(),amount);
        return new Result(true,displayName(target)+": "+stat.label()+" = "+value(target,stat).base()+(stat.attribute()?" base (effective "+value(target,stat).effective()+").":". Normal gameplay continues."));
    }
    public static Result reset(CommandSourceStack actor,LivingEntity target,String id) {
        String error=accessError(actor,target);if(error!=null)return new Result(false,error);
        var stat=find(target,id);if(stat==null||!stat.attribute())return new Result(false,"Only edited attribute bases have a saved original to restore.");
        double before=original(target,stat);
        if(!validOriginal(target,stat))return new Result(false,"No valid saved original for "+stat.label()+". Nothing changed.");
        restore(target,stat);audit(actor,target,"reset",stat.id(),before);
        return new Result(true,"Restored "+displayName(target)+"'s original "+stat.label()+" base: "+before+". Equipment and potion modifiers are preserved.");
    }
    public static Result resetAll(CommandSourceStack actor,LivingEntity target) {
        String error=accessError(actor,target);if(error!=null)return new Result(false,error);
        var edited=list(target).stream().filter(stat->stat.attribute()&&value(target,stat).edited()).toList();
        for(var stat:edited)if(!validOriginal(target,stat))return new Result(false,"Invalid saved original for "+stat.label()+". Nothing changed.");
        for(var stat:edited)restore(target,stat);
        audit(actor,target,"resetall","attributes",edited.size());
        return new Result(true,"Restored "+edited.size()+" original attribute bases for "+displayName(target)+". Current health, food and XP were not restored.");
    }
    private static void restore(LivingEntity target,Stat stat) {
        var entry=attribute(stat.id());var records=originals(target);var record=records.getCompoundOrEmpty(key(entry));
        ((AdminAttribute)target.getAttribute(entry)).infinity$expanded(false);
        target.getAttribute(entry).setBaseValue(record.getDoubleOr("original",entry.value().getDefaultValue()));
        if(entry.equals(Attributes.MOVEMENT_SPEED)&&target instanceof ServerPlayer player) {player.getAbilities().setWalkingSpeed(record.getFloatOr("original_walk_speed",(float)entry.value().getDefaultValue()));player.onUpdateAbilities();}
        records.remove(key(entry));writeOriginals(target,records);
        clampVitals(target);
    }
    /** Custom metadata loads after native attributes; restore flags before restoring high health. */
    public static void restoreExtended(LivingEntity target,net.minecraft.world.level.storage.ValueInput view) {
        var records=originals(target);
        for(var stat:list(target))if(stat.attribute()) {
            var entry=attribute(stat.id());var instance=target.getAttribute(entry);
            ((AdminAttribute)instance).infinity$expanded(expanded(stat) && records.getCompoundOrEmpty(key(entry)).getBooleanOr("expanded",false));
        }
        if(view!=null) {
            float health=view.getFloatOr("Health",target.getHealth());
            if(Float.isFinite(health))target.setHealth(Math.max(0,Math.min(health,target.getMaxHealth())));
            float absorption=view.getFloatOr("AbsorptionAmount",target.getAbsorptionAmount());
            if(Float.isFinite(absorption))target.setAbsorptionAmount(Math.max(0,Math.min(absorption,target.getMaxAbsorption())));
        }
        clampVitals(target);
    }
    private static boolean validOriginal(LivingEntity target,Stat stat) {
        double before=original(target,stat);
        if(!Double.isFinite(before)||before<stat.minimum()||before>stat.maximum())return false;
        if(stat.id().equals("movement_speed")&&target instanceof ServerPlayer) {
            double walk=originals(target).getCompoundOrEmpty(key(attribute(stat.id()))).getFloatOr("original_walk_speed",Float.NaN);
            if(!Double.isFinite(walk)||walk<stat.minimum()||walk>stat.maximum())return false;
        }
        return true;
    }
    private static void clampVitals(LivingEntity target) {
        target.setHealth(Math.min(target.getHealth(),target.getMaxHealth()));
        target.setAbsorptionAmount(Math.min(target.getAbsorptionAmount(),target.getMaxAbsorption()));
        if(target instanceof ServerPlayer player)player.resetSentInfo();
    }
    private static CompoundTag hungerData(ServerPlayer target) {
        var view=TagValueOutput.createWithContext(ProblemReporter.DISCARDING,target.registryAccess());target.getFoodData().addAdditionalSaveData(view);return view.buildResult();
    }
    static long xpAtLevel(int level) {
        long n=level;return n<=16?n*n+6*n:n<=31?(5*n*n-81*n+720)/2:(9*n*n-325*n+4440)/2;
    }
    private static int maximumXpLevel() {
        int low=0,high=100_000;
        while(low+1<high) {int mid=(low+high)/2;if(xpAtLevel(mid)<=Integer.MAX_VALUE)low=mid;else high=mid;}
        return low;
    }
    public static String describe(LivingEntity target) {
        return "Stats for "+displayName(target)+": "+String.join("; ",list(target).stream().map(stat->{var v=value(target,stat);return stat.id()+"="+v.base()+(stat.attribute()?" base / "+v.effective()+" effective":"");}).toList())+". Use /adminstats "+(target instanceof ServerPlayer?"<player>":"ai <entity>")+" set <stat> <value>, reset <stat>, or resetall.";
    }
    private static void audit(CommandSourceStack actor,LivingEntity target,String action,String stat,double amount) {
        System.out.println("[Infinity audit] "+actor.getTextName()+" adminstats "+action+" "+displayName(target)+" "+stat+" "+amount);
    }
    private static int reply(CommandSourceStack source,Result result) {
        if(result.success())source.sendSuccess(()->Component.literal(result.message()),false);else source.sendFailure(Component.literal(result.message()));return result.success()?1:0;
    }
    private static LivingEntity commandTarget(CommandContext<CommandSourceStack> ctx,String argument) throws CommandSyntaxException {
        var entity=EntityArgument.getEntity(ctx,argument);
        return entity instanceof LivingEntity living&&(!argument.equals("helper")||helper(living))?living:null;
    }
    private static int view(CommandSourceStack source,LivingEntity target) {
        String error=accessError(source,target);return reply(source,new Result(error==null,error==null?describe(target):error));
    }
    private static List<Stat> commandStats(CommandContext<CommandSourceStack> ctx,String argument) throws CommandSyntaxException {
        var target=commandTarget(ctx,argument);return target==null?List.of():list(target);
    }
    private static List<Stat> suggestedStats(MinecraftServer server,CommandContext<? extends SuggestionContext> ctx,String argument) throws CommandSyntaxException {
        var selector=ctx.getArgument(argument,EntitySelector.class);
        var first=selector.findSuggestions(server,ctx.getSource()).findFirst().orElse(null);
        var target=first instanceof LivingEntity living&&(!argument.equals("helper")||helper(living))?living:null;
        return target==null?List.of():list(target);
    }
    private static RequiredArgumentBuilder<CommandSourceStack,EntitySelector> targetCommands(String argument,boolean player) {
        return Commands.argument(argument,player?EntityArgument.player():EntityArgument.entity())
            .executes(ctx->view(ctx.getSource(),commandTarget(ctx,argument)))
            .then(Commands.literal("view").executes(ctx->view(ctx.getSource(),commandTarget(ctx,argument))))
            .then(Commands.literal("set").then(Commands.argument("stat",IdentifierArgument.id())
                .suggests(SuggestionProviders.serverOnly((server,ctx,builder)->SuggestionContext.suggest(suggestedStats(server,ctx,argument).stream().map(Stat::id),builder)))
                .then(Commands.argument("value",DoubleArgument.doubleArg()).executes(ctx->reply(ctx.getSource(),set(ctx.getSource(),commandTarget(ctx,argument),IdentifierArgument.getId(ctx,"stat").toString(),DoubleArgument.getDouble(ctx,"value")))))))
            .then(Commands.literal("reset").then(Commands.argument("stat",IdentifierArgument.id())
                .suggests(SuggestionProviders.serverOnly((server,ctx,builder)->SuggestionContext.suggest(suggestedStats(server,ctx,argument).stream().filter(Stat::attribute).map(Stat::id),builder)))
                .executes(ctx->reply(ctx.getSource(),reset(ctx.getSource(),commandTarget(ctx,argument),IdentifierArgument.getId(ctx,"stat").toString())))))
            .then(Commands.literal("resetall").executes(ctx->reply(ctx.getSource(),resetAll(ctx.getSource(),commandTarget(ctx,argument)))));
    }
    public static void register() {
        // Vanilla copies all current bases before COPY_FROM. Keep its movement/ability pair consistent
        // without replaying a stale admin override over later vanilla /attribute changes.
        ServerPlayerEvents.COPY_FROM.register((old,player,alive)->{
            var entry=Attributes.MOVEMENT_SPEED;
            if(originals(old).contains(key(entry))) {
                float speed=(float)player.getAttributeBaseValue(entry);
                player.getAbilities().setWalkingSpeed(speed);player.getAttribute(entry).setBaseValue(speed);
                player.onUpdateAbilities();
            }
        });
        CommandRegistrationCallback.EVENT.register((dispatcher,access,environment)->dispatcher.register(
            Commands.literal("adminstats").requires(CommunityServer.requireSource(AdminStats::allowedSource)).executes(ctx->{
                var player=ctx.getSource().getPlayer();
                if(player==null)return reply(ctx.getSource(),new Result(true,"Use /adminstats <player> to view or edit an online player's stats."));
                String error=accessError(ctx.getSource(),player);if(error!=null)return reply(ctx.getSource(),new Result(false,error));
                if(menuOpener!=null)menuOpener.accept(player);else ctx.getSource().sendSuccess(()->Component.literal(describe(player)),false);return 1;
            }).then(targetCommands("player",true))
              .then(Commands.literal("ai").then(targetCommands("helper",false)))));
    }
}
